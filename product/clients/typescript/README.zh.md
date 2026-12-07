# Longo App Protocol TypeScript 客户端

[English](README.md) | 简体中文

本目录包含孵化阶段 Longo App Protocol 的第一方、无运行时依赖客户端。有意设为 private，尚未作为 package 发布。

Java Runtime 拥有语义校验与写入。客户端仅拥有：

- 严格、有界的 JSONL 分帧和响应关联；
- 协议版本协商及有界并发多任务生命周期；
- 连续事件序列及事件唯一性检查；
- 无损最终/结构化 chunk 重建及 SHA-256 验证；
- 审批/控制请求以及有界 artifact/diff 读取；
- 对有界 Session list/fork/transcript/lineage 结果的精确验证，包括不可变模型 Profile、父节点闭包和封闭的 `COMPLETED/INCOMPLETE` committed-tail 枚举；
- 使用精确 argv、不经过 shell 的子进程监管。

它不实现 Agent 循环、Session store、Effect 策略、审批运行时语义、验证策略、持久恢复、sandbox 或远程服务。

## 验证

固定工具链为 Bun 1.3.14 和 TypeScript 7.0.2。在仓库根目录运行：

```bash
sh scripts/verify-typescript-client.sh
```

脚本从公开 npm registry 执行冻结依赖且不运行生命周期脚本的安装，执行严格类型检查、协议/客户端测试和 ESM Node 构建。生成的协议声明位于 `product/clients/protocol/generated/app-protocol.ts`，禁止手动修改。

## 已安装 package 验证

构建、创建本地 tarball，并从全新目录消费：

```sh
python3 scripts/verify-typescript-package.py
```

该门禁也是 `verify-typescript-client.sh` 的最后阶段。它检查 Node 和 Bun 下全部九个 package-name export、共享 constructor/error 身份、严格的外部 NodeNext 声明，以及 `./client` 入口的浏览器构建。使用 `--output PATH` 将验证证据保留在 checkout 外部。它不启动 Java 服务、不发布 package，也不授予 Managed/生产资格。

`npm pack --ignore-scripts` 要求先完成 `bun run build`。仅分发 `dist`、中英两版 README 与正常 package metadata。生成的协议声明包含于 `dist/types`，没有 package export 访问 checkout 源码。Bun ESM splitting 在根入口与子路径间保留共享类身份。

根入口拥有 Node 进程监管。浏览器消费者使用 `@ohyusu/longo-app-client/client`；它可达的共享 chunks 不含 Node 运行时 import。`@types/node` 是显式生产**类型**依赖，因为现有 `TransportExit.signal` 合同使用 `NodeJS.Signals`。保留的声明引用即使在消费者设置 `types: []` 时也会加载该依赖。没有新增 JavaScript 运行时依赖，也不复制或扩大 signal union。

Web、Desktop 和 Terminal 消费同一个 package exports。在产品客户端目录执行 `bun run prepare:client`，安装锁定依赖并物化私有 App Client 快照。检查、测试与构建通过各自的 `bun run` pre-hook 自动调用准备步骤。快照在独立目录中基于精确 SDK 及生成协议源码构建，相同输入复用构建。产品客户端不读取 SDK 的共享 `dist` 或彼此安装的 package。编辑输入期间不要对同一产品客户端并发执行安装或构建。

## Host 接入

应用提供精确的 Java 命令和所有由应用拥有的模型/工作区配置。不经过 shell：

```ts
import {
  LongoAppClient,
  spawnAppServer,
} from "@ohyusu/longo-app-client";

const transport = spawnAppServer({
  command: javaExecutable,
  args: appServerArguments,
  cwd: workspace,
  env: approvedEnvironment,
});
const client = new LongoAppClient(transport, {
  clientVersion: "my-longo-host/0.1.0",
});

await client.initialize();
const run = await client.startRun({
  prompt: "Fix the failing test and verify the focused module.",
  inputId: crypto.randomUUID(),
  sessionId: "",
  intent: "NORMAL",
  approvalPolicy: "REQUEST_APPROVAL",
  metadata: {},
});

// A Host that advertises parallelRuns can run independent Sessions
// concurrently. Events and terminal values stay keyed by Java-issued Run ID.
const parallel = await client.startRun({
  prompt: "Audit the persistence boundary in parallel.",
  inputId: crypto.randomUUID(),
  sessionId: "",
  intent: "NORMAL",
  approvalPolicy: "AUTO_REVIEW",
  metadata: {},
});
const [terminal, parallelTerminal] = await Promise.all([
  client.waitForTerminal(run.runId),
  client.waitForTerminal(parallel.runId),
]);
await client.shutdown();
```

每次 start 都需要 `NORMAL` 或 `RECOVERY`。不得对任意 Session 发送 `RECOVERY`：先调用受 capability 门控的 `recoverSession(...)`，再精确一次使用返回目标。Java Host 在构建 Provider 前拒绝不完整的普通 continuation、非恢复目标、已消费的恢复分支及已完成边界的恢复。

通过 `onEvent` 观察审批请求；Host 必须展示精确请求并调用 `respondApproval`。接收事件不等于有权编造或扩大操作。客户端协议违规会关闭其拥有的进程，并拒绝所有等待中的请求/run waiter。

## Alpha 限制

App Server 接纳 1 至 8 个 active Run，具体由 Host 显式声明，每进程累计 256 个 Run。随附本地工作区 Host 当前接纳一个 Run，避免两个 Agent 竞争同一个 checkout；隔离的多工作区 Host 可声明最多八个。每个 Run 获得新的 Host 资源，终态 artifact/diff 证据在固定进程上限内保留。Renderer 启动使用 `initializeOrAttach()`：先通过 `runtime/attach` 读取 Host 冻结的协商，再通过 `runtime/list` 和精确的逐 Run 快照重建当前 Run 成员关系。新 Host 显式返回 `NOT_INITIALIZED` 时允许一次 initialize 请求；若有竞争的已接纳 initialize，则通过最后一次只读 attach 恢复。

此路径无需保留浏览器初始化 metadata，要求 Host 提供 `runtime/attach`。第一方 Host 与 SDK/Web 一起升级；旧 Host 的 `METHOD_NOT_FOUND` 会结束此次握手。现有 `initialize()` 和 `resumeInitialization()` API 仍供调用方使用。使用 `resumeInitialization()` 的调用方必须将已验证并保留的协商绑定到传输的精确进程 epoch，再调用 `reattachRuntime()` 读取当前 Run 事实。不提供远程 auth、多租户 daemon 或公开兼容性承诺。发布仍要求跨语言 golden corpus、传输/竞争/soak 证据、安全审查及 `docs/reference/APP_SERVER_PROTOCOL.zh.md` 中规定的两个第一方消费者。
