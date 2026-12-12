# Longo Code Web

[English](README.md) | 简体中文

这是内置于 `longo-web` 的本地优先 React 工作台。已安装产品可在授权工作区运行 `longo code --web`。源码构建需要 JDK 21+、Bun 1.3.14、Node.js 22.12.0+ 及[配套 CompileFlow 依赖](../../../integrations/compileflow/README.zh.md)，具体步骤见[共享界面及源码启动器配置](../desktop/README.zh.md#源码快速入门)。

产品层负责会话、时间线、输入框及变更审查。Base UI、TanStack Virtual、Lexical、Streamdown 和 Pierre Diffs 等第三方库统一封装在 `src/foundation` 中，`src/product` 不直接引用这些库。运行 `bun run verify:dependencies` 检查依赖关系。

业务状态统一从 `@ohyusu/longo-app-client/projection` 通过 `useSyncExternalStore` 读取。React 自身的状态只用于临时界面交互。

Java 启动器通过 `LONGO_EXECUTION_MODE` 选择 `local`（默认）或 `managed` 模式。Managed 模式使用 `ManagedSessionProductHost` 连接已有的 Managed 会话服务。源码运行和打包都使用 Maven 的 `managed-product,desktop-product-providers` 配置；安装包还必须在 `EXECUTION_MODES` 中声明支持 Managed 模式。

从源码启动前，将 `LONGO_MANAGED_CONFIGURATION_FILE` 指向已有的私有产品配置文件。Managed 服务负责数据库、会话接纳和执行，Web Host 作为客户端连接服务。浏览器界面不接收执行模式、数据库配置或凭据。浏览器访问桌面应用的会话时，使用该应用已有的 Java Web Host。`longo serve`、`longo app-server` 和 `longo web` 的用法及准备工作见 [Managed 安装指南](../../../packaging/managed/README.zh.md)。

每次界面启动时，SDK 通过 `initializeOrAttach()` 连接同一个 Java Host。`runtime/attach` 只读取已经协商的能力，正在运行的任务通过宿主的目录和快照重新获取。只有宿主明确返回 `NOT_INITIALIZED` 时才进行初始化。因此即使浏览器从未保存初始化信息，或本地存储不可用，仍能恢复界面。Java Host、SDK 和 Web 必须配套升级；如果旧宿主不支持 `runtime/attach`，返回 `METHOD_NOT_FOUND` 时停止连接。

## 会话命令与可携带的任务引用

浏览器在两个按会话创建范围隔离的本地日志中分别保存原 Session 命令和 Git 交付请求。同源的多个页面通过 Web Locks 串行执行每份日志的读取、修改和写入；释放锁后才向原服务发送请求。命令接纳与执行仍由 Java Host 决定，浏览器日志不是会话存储，也不能证明命令成功。

浏览器不支持 Web Locks 时，不能保存新的共享日志记录，但仍可读取已有记录；打开任务引用不需要修改存储时也可以使用。复制或保存引用前重新读取交付日志。版本 1 的任务引用包含确切的 Session 或 Turn 目标及该会话保留的原交付请求，并非新命令。导入时核对目标，拒绝冲突的操作 ID 或审查标识；需要写入时通过交付日志锁处理。导入不会提交交付命令。如果提交说明包含业务信息，请妥善保管引用。

实现见 [session-journal-storage.ts](src/product/session/session-journal-storage.ts)、[session-task-reference.ts](src/product/session/session-task-reference.ts) 和 [session-control-store.ts](src/product/session/session-control-store.ts)。浏览器记录用于辅助恢复丢失响应，实际结果仍查询原 Host 回执。回执仅表示输入已受理，不代表仍在排队。受理后界面刷新原会话的输入队列；读取失败时保留已有事件记录。切换到尚未加载的会话时，先保留原任务界面，直到可以应用目标对话记录；较新的导航取代待完成的旧读取，旧聚合结果不能覆盖更新的输入记录。恢复操作直接读取所需会话并核对新分支的来源关系，不依赖当前目录分页恰好包含目标。

## 单元测试

在本目录执行 `bun run check` 和 `bun run test`。测试脚本使用 Vitest 及其 jsdom 配置，不直接使用 Bun 内置的测试运行器。对于自带 Web Storage API 的 Node 版本，Vitest 工作进程关闭 Node 的这项 API，使存储测试使用 jsdom 的浏览器 Storage 和 StorageEvent 对象。

## 源码运行测试

使用仓库指定的 Bun 版本，运行以下三项冒烟测试。默认启动当前源码构建的 Java Host，而不是旧版本安装包：

```bash
bun run smoke:daily-workflow
bun run smoke:active-recovery
bun run smoke:response-loss-recovery
```

测试使用临时工作区和无需付费 API 的本地测试模型：

- `smoke:daily-workflow` 检查从创建任务、审批、修改代码到审查变更、运行检查和 Git 交付的完整流程。
- `smoke:active-recovery` 在模型输出、审批及工具执行期间重新启动浏览器界面，检查能否恢复原任务。
- `smoke:response-loss-recovery` 在 Java 接纳任务后断开浏览器连接，等待首次模型调用开始，再重启 Java Host。检查已保存的草稿是否被识别为 `ALREADY_COMMITTED`，并确认没有重复执行模型调用。

`LONGO_HOST_LAUNCHER` 可以指定其他源码启动器；`LONGO_PRODUCT_LAUNCHER` 可以指定产品可执行文件。安装包的测试见 [Longo Code Desktop](../desktop/README.zh.md)。
