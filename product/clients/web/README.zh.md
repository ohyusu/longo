# Longo Code Web

[English](README.md) | 简体中文

内置于 `longo-web` 的 Local-first React 工作台。

Product 层拥有 Session、Timeline、Composer 和 Review/Evidence。第三方库隔离在 `src/foundation` 后：Base UI、TanStack Virtual、Lexical、Streamdown 和 Pierre Diffs。`src/product` 不得直接导入这些引擎；`bun run verify:dependencies` 强制验证边界。

领域状态仅通过 `useSyncExternalStore` 来自 `@ohyusu/longo-app-client/projection`。React state 限于暂态展示状态。

Java launcher 接受 `LONGO_EXECUTION_MODE=local`（默认）或 `managed`。Managed 模式选择 `ManagedSessionProductHost` 并连接已有 Managed Session service。源码与打包 launcher 使用同一 `managed-product,desktop-product-providers` Maven graph；打包后的 Managed 启动还需要其 `EXECUTION_MODES` capability 条目。

源码启动前将 `LONGO_MANAGED_CONFIGURATION_FILE` 设置为已有私有 Product 配置。Service 拥有数据库状态、Session 接纳与执行；Web Host 是其 client。Renderer 不接收 execution mode、数据库配置或凭据。Browser 通过该 Desktop 既有 Java Web Host 访问 Desktop session。固定安装入口 `longo serve`、`longo app-server` 和 `longo web` 及显式外部准备条件见 [Managed 安装指南](../../../packaging/managed/README.zh.md)。

每次 Renderer 启动针对同一 Java Host 调用 SDK 的 `initializeOrAttach()`。只读 `runtime/attach` 响应提供原协商 capabilities，当前 Run membership 来自 Host catalog 与 snapshots。只有显式 `NOT_INITIALIZED` 才允许新初始化。因此即使本地 initialization metadata 从未保存或浏览器存储不可用，Renderer 恢复仍可用。第一方 Java Host 和 SDK/Web 一同更新：该握手需要 `runtime/attach`，遇到旧 Host 的 `METHOD_NOT_FOUND` 停止。

## 真实源码产品 smoke

使用仓库固定 Bun 版本，两个 smoke 命令默认启动当前 Java 源码 Host，而非旧打包 release：

```bash
bun run smoke:daily-workflow
bun run smoke:active-recovery
bun run smoke:response-loss-recovery
```

第一项针对一次性 workspace 与本地无费用 Provider，证明完整 task → approval → patch → live Review → check → terminal Review → Git delivery 循环。第二项在 streaming、approval 和 governed tool execution 期间使 Renderer 崩溃并恢复。第三项在 Java 确认新 task 后断开 Browser transport，等到首次 Provider turn 开始，终止并以新 WebSocket epoch 重启 Java Host，再证明保留的结构化 draft 核验为 `ALREADY_COMMITTED`，只有一次 Session occurrence 且无第二次 Provider dispatch。`LONGO_HOST_LAUNCHER` 可选择另一个直接源码 Host；`LONGO_PRODUCT_LAUNCHER` 显式选择产品 executable。打包 Desktop 证据仍由 `product/clients/desktop` 拥有，绝不将可能过期 release 复用为源码产品证据。
