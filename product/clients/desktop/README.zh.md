# Longo Code Desktop

[English](README.md) | 简体中文

Longo Code Desktop 使用 Electron 运行共享 Web 界面。它启动本地 Java Host，收到有大小限制的启动消息后建立连接。Electron 管理窗口、凭据和进程生命周期；任务及 Agent 执行由 Java 负责。

## Windows alpha 支持范围

未配置 OCI 运行器时，Windows 原生环境支持规划模式，可读取项目并生成方案。Host 为这类任务授予读取和交互能力、拒绝模型请求的文件修改，并在执行层禁用命令调度。

默认审批策略下的编码任务需要受支持的命令沙箱。内置 Java Host 在创建新任务状态前检查所需命令运行器。本地沙箱支持 macOS 和 Linux，显式配置的 OCI 后端要求 POSIX 宿主文件系统及有效运行器。运行器存在并不证明隔离能够成功，见[执行可靠性](../../../docs/reference/EXECUTION_RELIABILITY.zh.md)。

打包测试检查首次设置、界面启动及 Java 进程退出，然后验证默认策略在首次模型调用前拒绝任务且保留草稿。仅在使用本地模拟供应商的临时测试工作区中，显式选择完全访问权限，验证只读工具、Host 崩溃后仍可审查的文件修改及跨项目任务恢复。Windows 的恢复操作会发布恢复分支，但新 Run 因默认审批策略仍需不可用的命令沙箱，在再次调用模型前被拒绝；这不构成 Windows 命令沙箱或命令审批执行认证。macOS 和 Linux 保留完整的命令与审批恢复场景。具体构建结果见 [Desktop 平台验证的 Windows 作业](https://github.com/ohyusu/longo/actions/workflows/desktop-platform.yml)。

## Linux 打包验证

Ubuntu 验证机限制非特权用户命名空间时，Desktop 工作流仅为本次解包的 Electron 可执行文件加载临时 AppArmor 配置，使 Chromium 能启用沙箱。打包命令结束时移除配置。这验证的是解包应用；在发行版默认策略下启动已安装的 DEB 或 AppImage 仍需独立安装测试。

## 源码快速入门

安装 JDK 21+、Bun 1.3.14、Node.js 22.12.0+，并[构建配套 CompileFlow 依赖](../../../integrations/compileflow/README.zh.md)。Node 用于运行固定版本的 Electron 安装程序及命令行工具。Local 和 Managed 源码启动器都使用完整产品 Maven 依赖。在 macOS 或 Linux 上，从仓库根目录运行：

```bash
cd product/clients/web
bun run prepare:client

cd ../desktop
bun run prepare:client
node node_modules/electron/install.js
LONGO_HOST_LAUNCHER="$PWD/../../../scripts/run-source-web-host.sh" bun start
```

保持依赖生命周期脚本禁用。这里显式运行 Node 命令，只安装并校验当前平台的固定 Electron 运行时，首次下载需要网络。Web 和 Desktop 分别维护锁定文件及安装目录，日常构建不重新解析依赖。

如果 PATH 中的 Bun 版本不匹配，直接使用已安装的 1.3.14，也可运行 `npx --yes bun@1.3.14 run smoke:source`。有意修改依赖后，在 Desktop 目录执行 `bun run update:lock`，由 npm 解析覆盖项并更新 Bun 锁定文件。日常安装使用 `bun install --frozen-lockfile`。

`bun start` 重新构建 Web 界面，源码启动器在发送启动消息前重新构建 Java 并刷新资源。使用仓库的 Maven Wrapper 即可，不必另行安装 Maven。打开首次设置不需要模型密钥。

## 发布边界

为匹配的 Maven 和 Desktop 版本创建 GitHub Release。需要附加签名安装包时，显式指定对应标签启动工作流：

```bash
gh workflow run desktop-platform.yml --ref v0.1.0-alpha.1 -f publish_installers=true
```

工作流在签名和上传前核对发布标签与工作流提交。macOS 需要签名、公证凭据，Windows 需要签名凭据；Linux 生成 AppImage 和 DEB。工作流将安装包、blockmap、更新清单和 SHA256SUMS 附加到已有 Release。启用不可变发布时，应在草稿阶段上传。详见[发布指南](../../../docs/RELEASING.zh.md)。

本地未签名构建不需要付费签名凭据。macOS 私人自用可执行 `bun run package:local-dir`；它只生成未签名应用，不生成安装包，也不能用于分发。

更新遵循已安装版本的渠道，预发布版可接收预发布更新，稳定版不接收。**Settings → App updates** 可离线显示当前版本；只有用户主动检查才访问发布源，安装还需再次确认。Java 任务正在执行、取消、等待审批或等待回答时，禁止安装更新。**Help → Check for Updates…** 打开同一设置页，不绕过限制。禁止降级、后台下载及退出时自动安装。

### 选择 Desktop profile

安装版使用 Longo Code，源码开发使用 Longo Code Dev。直接启动上游 Electron.app 时，macOS 仍可能显示 Electron。通过 `--user-data-dir=/absolute/path` 选择另一配置目录。使用另一构建打开同一工作区前，先关闭旧应用及 Java Host。

切换构建前备份工作区和配置目录。使用产生未完成修改的构建完成或恢复这些修改，重新启动时核对项目、Session 及工作树绑定。不同应用标识可能需要操作系统重新授权或输入密钥。

安装版 ID 为 io.github.ohyusu.longo.code；Linux 安装 io.github.ohyusu.longo.code.desktop，使用匹配的反向域名窗口标识及 longo-code 可执行文件。源码开发使用独立 .dev 标识，打包使用固定 electron-builder 26 配置。

### 模型配置与凭据

OpenAI 兼容网关的密钥绑定完整 HTTPS Base URL，包括路径。如果旧版只按模型服务保存密钥，需要针对预期 URL 重新输入一次；旧加密文件保持不变。环境变量方式须同时提供匹配的 OPENAI_COMPATIBLE_API_KEY 和 LONGO_BASE_URL。

启动时如果活动密钥无法解密或操作系统凭据后端不可用，会打开原设置页，保留模型服务、模型和端点。用户显式重新输入密钥；取消则退出，不修改加密值。成功保存后允许一次重启，再次失败时关闭并显示诊断。不自动迁移或复制 Keychain 条目。

首次设置使用固定安全来源 longo-onboarding://app/，只提供打包的 HTML、CSS 和两个 JavaScript 文件，不开放任意文件 URL。读取本地配置和凭据存在状态前，所有配置控件保持禁用。读取失败时，通过 Retry 重试；退出和语言切换仍可用。迟到的配置不会覆盖用户已输入的内容。没有键盘或指针占用焦点时，成功读取后聚焦缺失密钥，失败时聚焦 Retry；后台启动不抢占系统焦点。

内置 DeepSeek 模型包提供 deepseek-flash（DeepSeek V4.1 Flash）、deepseek-v4-flash 和 deepseek-v4-pro；实际选择取自已安装模型目录，而不是 Renderer 任意传入的模型 ID。Workbench 设置使用相同控件。

新密钥经顶层窗口的 preload 接口交给 Electron safeStorage，使用 macOS Keychain、Windows DPAPI 或 Linux libsecret/KWallet。Linux basic_text 及未知后端被拒绝。私有 userData 目录仅保存加密封装；密钥不进入进程参数、日志、产品配置、App Protocol、界面持久化或 Agent 历史，已有密钥不会读回界面。显示设置、检查或删除封装无需解锁凭据后端。Main 只在保存新密钥或构建 Java 环境时使用后端。移除密钥前，停止仍持有该密钥的 Host。

普通打包目录和安装包使用正式 safeStorage 路径。macOS 打包测试在可丢弃配置目录使用模拟 Keychain，不访问登录 Keychain。源码测试及 package:local-dir 可使用仅所有者可访问、与模型服务绑定的 0600 权限凭据封装，因为临时签名没有稳定 Keychain 标识；它不进入 package:dir 或安装包。验证拒绝原生 Node 扩展。

### 窗口安全与恢复

沙箱内的界面与 `longo code --web` 共用仅监听本地回环地址的 Java Product Host。IPC 只接受当前随机端口 127.0.0.1 来源的自有顶层窗口。URL fragment 中的一次性启动凭据转换为 HttpOnly 进程会话，不通过 IPC 或 App Protocol 传递。Electron 使用随 Java 进程生命周期结束的非持久 partition。Chromium 权限默认拒绝，仅允许该窗口内用户发起、经过清理的剪贴板写入；不允许嵌入 webview。

macOS 关闭最后一个窗口时只隐藏窗口，保留界面和已认证连接，Java 任务可以继续运行。所有新增提醒均属于同一任务时，原生通知可恢复对应 Session；通知内容不包含标题、路径、命令、文件名或提示词。Electron 只传递有大小限制的不透明 Session ID，界面按当前 Java 记录解析。多个任务的汇总通知不自动选择任务。点击 Dock 图标恢复窗口，显式 Quit 先结算 Host 再退出。Windows 和 Linux 保持关闭即退出。

Navigate 菜单通过 CommandOrControl+K 打开原 Command Center。Electron 仅发送 open-command-center 意图，可用状态、搜索及对话框由界面管理。

界面崩溃或异常退出时，每滚动一分钟最多自动重载三次，不重启 Java；替换界面使用 App Protocol 重放及重新同步恢复原任务。主动终止、启动或完整性失败、重复崩溃，以及仍存活但无响应的界面，需要用户明确选择恢复。

修改默认模型或推理强度需要重启 Product。界面根据 Java 当前任务状态检查是否允许操作，只有没有正在执行或等待交互的任务时才允许重启。Electron 保存配置并管理进程，不自行判定 Session 或 Run 状态。

### Local 和 Managed 启动

安装版直接使用内置 jlink Java 和 Host，不包含或调用 Terminal、Bun 或第二套 Agent 运行时。Desktop 和 Browser 共用 Java 管理的非秘密配置及凭据规则。

源码开发时，LONGO_PRODUCT_LAUNCHER 可指定完整 longo 可执行文件；LONGO_HOST_LAUNCHER 指定直接 Java 开发启动器。安装版忽略这两个覆盖值，缺少内置 Host 时拒绝启动：

```bash
LONGO_HOST_LAUNCHER="$PWD/../../../scripts/run-source-web-host.sh" bun start
```

LONGO_EXECUTION_MODE 选择 local（默认）或 managed。Managed 还需设置 LONGO_MANAGED_CONFIGURATION_FILE 为已有私有产品配置。ManagedSessionProductHost 连接已有服务，不另建受理或执行服务。

通过 `LONGO_EXECUTION_MODE=managed bun run package:prepare` 增加 Managed 支持。装配检查真实 JDK 21+、Managed/Service/Client/PostgreSQL 类及 SBOM，并在 EXECUTION_MODES 中记录两种模式。Local-only 包拒绝 Managed。工作区 worker 使用独立 JDK 17，配置路径只进入 Java 环境，不进入界面或 JVM 参数。按[Managed 安装指南](../../../packaging/managed/README.zh.md)准备服务、Release、目录及 worker 配置；启动器不迁移旧原型目录。

### 验证桌面应用

| 命令 | 检查范围 |
|---|---|
| bun run verify | 类型检查、原生扩展检查、测试及外壳构建 |
| bun run smoke:source | 首次设置及源码产品编码、恢复流程 |
| bun run smoke:onboarding-source | 仅首次设置 |
| bun run smoke:workflow-source | 编码、恢复流程，不重新构建首次设置分发物 |
| bun scripts/smoke-source-app.ts --renderer-crash | 构建当前界面及本地外壳后，单独验证界面崩溃 |
| bun run smoke:packaged | 实际安装包目录生命周期及内置 Host |

源码测试使用可丢弃配置、工作区、Session 目录及状态文件。完整流程先构建一次当前 Host，采用与打包相同的 runtime/jre、runtime/lib、runtime/bin 布局，分别记录构建与启动耗时。可选 --source-launcher 改为启动时构建，耗时不能与内置 Host 直接比较。源码管理检查允许 60 秒，打包检查 20 秒；分别限制 stdout 和 stderr。测试等待真实界面条件，不依赖固定 IPC 延迟。

首次设置测试覆盖 /models 的拒绝、暂不可用、READY，显式离线继续，读取失败后 Retry，以及切换到 Java 支撑的界面，不联系真实模型服务。测试密钥只保留在可丢弃私有目录。

通过 --project-task-switch 选择工作流脚本中的项目切换场景；单场景不等于完整通过。LONGO_DESKTOP_SMOKE_KEEP_ROOT=1 保留隔离测试材料，LONGO_DESKTOP_SMOKE_TRACE=1 输出固定进度标签，不转发密钥及原 Host 输出。可视导航测试需要桌面解锁，检查界面可见、帧回调及准确选中项，不关闭 Chromium 默认后台节流。

视觉检查时，在 http://127.0.0.1:4173 启动共享 Vite 界面，再执行 `bun start:fixture` 或 `bun start:fixture approval-long`。使用真实 Electron 窗口及 preload 打开既有测试界面，不启动第二运行时。开发测试入口不修改工作区或产品配置，安装版完全忽略它。

打包冒烟检查冷启动、空闲或活动 Host 故障、活动 Run 中界面崩溃、macOS 后台保留，以及从其他项目重新打开原任务而不新增模型调用。流式生成时 Java 崩溃必须保留 RECOVERY_REQUIRED，只有用户明确操作才准备恢复分支。测试还在没有系统 JDK 或 Node 时运行打包的 `longo code --web --no-open`，检查共享界面、本地 CSP、一次性启动会话及重放拒绝。真实签名应用的凭据升级及安装包仍需各原生平台单独验证，源码或未签名测试不能代替。

冷启动从 Electron 主模块开始计时，到渲染器内 Java 支撑的产品界面已挂载且可见为止。编码工作区还需结束首次读取已保存产品状态的过程，测试才记录就绪或开始恢复场景。这一信号也包含读取失败后的既有降级界面，要求恢复特定状态的场景仍需单独核对该状态。

每行 `[desktop-startup]` 对应一个场景，各阶段的毫秒数都从同一起点累计。发行要求 p95 不超过 5,000 毫秒，单次最长不超过 7,500 毫秒。样本包含使用已保存的供应商和模型配置首次启动的场景，日志标记为 `saved-configuration`。Linux 测 8 次，Windows 和 macOS 各测 9 次，按最近秩算法，本轮最慢的一次就是 p95。
