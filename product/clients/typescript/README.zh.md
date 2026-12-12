# Longo App Protocol TypeScript 客户端

[English](README.md) | 简体中文

这是 Longo App Protocol 的 TypeScript 客户端，不依赖其他 JavaScript 运行时库。目前从源码仓库使用，尚未发布到 npm。

Java 进程负责校验操作和管理执行，客户端负责：

- 严格、有界的 JSONL 分帧和响应关联；
- 协议版本协商及多个并发任务的生命周期管理；并发数量有明确上限；
- 连续事件序列及事件唯一性检查；
- 无损重组最终输出及结构化数据分片，并验证 SHA-256；
- 审批和控制请求，以及有大小限制的制品与变更读取；
- 对有界 Session list/fork/transcript/lineage 结果的精确验证，包括不可变模型 Profile、父节点闭包和封闭的 `COMPLETED/INCOMPLETE` committed-tail 枚举；
- 使用明确的 argv 参数直接启动并管理子进程，不经过 shell。

Agent 循环、会话存储、Effect 策略、审批、验证、持久恢复及沙箱均由 Java 宿主处理；客户端不提供远程服务。具体方法与能力契约见[App Server 协议参考](https://github.com/ohyusu/longo/blob/main/docs/reference/APP_SERVER_PROTOCOL.zh.md)。

## 验证

固定工具链为 Bun 1.3.14 和 TypeScript 7.0.2。在仓库根目录运行：

```bash
sh scripts/verify-typescript-client.sh
```

脚本从公开 npm registry 执行冻结依赖且不运行生命周期脚本的安装，执行严格类型检查、协议/客户端测试和 ESM Node 构建。生成的协议声明位于 `product/clients/protocol/generated/app-protocol.ts`，禁止手动修改。

## 验证安装包

构建本地安装包，并在一个全新目录中测试：

```sh
python3 scripts/verify-typescript-package.py
```

这也是 `verify-typescript-client.sh` 的最后一步。它检查 Node 和 Bun 中九个包导出入口、共享构造函数和错误类型的一致性、外部项目的 NodeNext 类型声明，以及 `./client` 浏览器构建。使用 `--output PATH` 可将测试结果保存在源码目录外。脚本仅检查客户端安装包，不启动 Java 服务或发布 npm 包。Managed 和生产部署另有测试。

执行 `npm pack --ignore-scripts` 前，先运行 `bun run build`。安装包只包含 `dist`、中英文 README 及包元数据。生成的协议声明位于 `dist/types`，所有导出都不依赖源码目录。Bun 的 ESM 分包保留主入口和子路径之间的共享类标识。

主入口提供 Node 子进程管理。浏览器使用 `@ohyusu/longo-app-client/client`；它可达的共享 chunks 不含 Node 运行时 import。`@types/node` 是显式生产**类型**依赖，因为现有 `TransportExit.signal` 合同使用 `NodeJS.Signals`。保留的声明引用即使在消费者设置 `types: []` 时也会加载该依赖。没有新增 JavaScript 运行时依赖，也不复制或扩大 signal union。

Web、Desktop 和 Terminal 使用相同的包导出接口。在产品客户端目录执行 `bun run prepare:client`，安装锁定的依赖，并为该客户端构建独立的 App Client 副本。检查、测试与构建通过各自的 `bun run` pre-hook 自动调用准备步骤。快照在独立目录中基于精确 SDK 及生成协议源码构建，相同输入复用构建。产品客户端不读取 SDK 的共享 `dist` 或彼此安装的 package。编辑输入期间不要对同一产品客户端并发执行安装或构建。

## Host 接入

应用负责提供 Java 命令及模型、工作区配置。SDK 直接启动子进程，不经过 shell：

```ts
import {
  LongoAppClient,
  plainPromptSubmission,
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

try {
  await client.initialize();
  const run = await client.startRun({
    prompt: plainPromptSubmission("Reply with a one-sentence greeting."),
    inputId: crypto.randomUUID(),
    sessionId: "",
    intent: "NORMAL",
    approvalPolicy: "REQUEST_APPROVAL",
    metadata: {},
  });
  if (run.outcome === "STARTED") {
    const terminal = await client.waitForTerminal(run.runId);
    console.log(terminal.finalText);
  }
  await client.shutdown();
} finally {
  await client.close();
}
```

新任务使用新的 inputId。重试同一提交时，保留原标识及参数。ALREADY_COMMITTED 指向原 Run，不会产生新的终态事件。提交前保留确切的输入标识及参数。`AppRequestNotSent` 表示客户端在首次写入前拒绝了排队请求；已交给传输层后的传输失败不能证明未受理。应查询原任务或回执，而不是生成新 input ID。宿主声明 parallelRuns 时，独立会话可以并发执行，但不超过 maxActiveRuns。

普通任务使用 NORMAL。恢复中断任务时，先调用 recoverSession(...)，再使用 RECOVERY 启动返回的目标。宿主声明 deliveryRecovery 且已完成会话仍有待核验的工作区时，可以使用 DELIVERY_RECOVERY。

通过 `onEvent` 观察审批请求；接入方的客户端必须展示准确请求并调用 `respondApproval`。接收事件不等于有权编造或扩大操作。客户端协议违规会关闭其拥有的进程，并拒绝所有等待中的请求/run waiter。

## Alpha 限制

App Server 接纳 1 至 8 个 active Run，具体由 Host 显式声明，每进程累计 256 个 Run。随附本地工作区 Host 当前接纳一个 Run，避免两个 Agent 竞争同一个 checkout；隔离的多工作区 Host 可声明最多八个。每个 Run 获得新的 Host 资源，终态 artifact/diff 证据在固定进程上限内保留。Renderer 启动使用 `initializeOrAttach()`：先通过 `runtime/attach` 读取 Host 冻结的协商，再通过 `runtime/list` 和精确的逐 Run 快照重建当前 Run 成员关系。新 Host 显式返回 `NOT_INITIALIZED` 时允许一次 initialize 请求；若有竞争的已接纳 initialize，则通过最后一次只读 attach 恢复。

此路径无需保留浏览器初始化 metadata，要求 Host 提供 `runtime/attach`。第一方 Host 与 SDK/Web 一起升级；旧 Host 的 `METHOD_NOT_FOUND` 会结束此次握手。现有 `initialize()` 和 `resumeInitialization()` API 仍供调用方使用。使用 `resumeInitialization()` 的调用方必须将已验证并保留的协商绑定到传输的精确进程 epoch，再调用 `reattachRuntime()` 读取当前 Run 事实。不提供远程 auth、多租户 daemon 或公开兼容性承诺。发布仍需要跨语言固定协议语料、传输与竞态测试、长期运行检查、安全审查及[App Server 协议参考](https://github.com/ohyusu/longo/blob/main/docs/reference/APP_SERVER_PROTOCOL.zh.md)中的两个第一方消费者。
