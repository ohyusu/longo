# Longo Code Web

[English](README.md) | 简体中文

这是内置于 `longo-web` 的本地优先 React 工作台。

产品层负责会话、时间线、输入框及变更审查。Base UI、TanStack Virtual、Lexical、Streamdown 和 Pierre Diffs 等第三方库统一封装在 `src/foundation` 中，`src/product` 不直接引用这些库。运行 `bun run verify:dependencies` 检查依赖关系。

业务状态统一从 `@ohyusu/longo-app-client/projection` 通过 `useSyncExternalStore` 读取。React 自身的状态只用于临时界面交互。

Java 启动器通过 `LONGO_EXECUTION_MODE` 选择 `local`（默认）或 `managed` 模式。Managed 模式使用 `ManagedSessionProductHost` 连接已有的 Managed 会话服务。源码运行和打包都使用 Maven 的 `managed-product,desktop-product-providers` 配置；安装包还必须在 `EXECUTION_MODES` 中声明支持 Managed 模式。

从源码启动前，将 `LONGO_MANAGED_CONFIGURATION_FILE` 指向已有的私有产品配置文件。Managed 服务负责数据库、会话接纳和执行，Web Host 作为客户端连接服务。浏览器界面不接收执行模式、数据库配置或凭据。浏览器访问桌面应用的会话时，使用该应用已有的 Java Web Host。`longo serve`、`longo app-server` 和 `longo web` 的用法及准备工作见 [Managed 安装指南](../../../packaging/managed/README.zh.md)。

每次界面启动时，SDK 通过 `initializeOrAttach()` 连接同一个 Java Host。`runtime/attach` 只读取已经协商的能力，正在运行的任务通过宿主的目录和快照重新获取。只有宿主明确返回 `NOT_INITIALIZED` 时才进行初始化。因此即使浏览器从未保存初始化信息，或本地存储不可用，仍能恢复界面。Java Host、SDK 和 Web 必须配套升级；如果旧宿主不支持 `runtime/attach`，返回 `METHOD_NOT_FOUND` 时停止连接。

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
