# Longo Code Desktop

[English](README.md) | 简体中文

面向 Desktop 的 Electron Host，使用共享 `product/clients/web` Renderer。它启动 Java local host，消费恰好一个有界 startup frame；不轮询 health，也不通过 Electron main 代理 Agent 状态。

## 源码快速入门

安装 JDK 21+、Bun 1.3.14 和 Node.js 22.12.0+，并[构建配套的 CompileFlow 依赖](../../../integrations/compileflow/README.zh.md)。
Node.js 运行固定 Electron package 的 installer 和 CLI。
当前源码 launcher 在 Local 和 Managed 模式均使用完整 Product Maven graph。在 macOS 或 Linux 上从全新 repository checkout 运行：

```bash
cd product/clients/web
bun run prepare:client

cd ../desktop
bun run prepare:client
node node_modules/electron/install.js
LONGO_HOST_LAUNCHER="$PWD/../../../scripts/run-source-web-host.sh" bun start
```

保持依赖 lifecycle scripts 禁用。显式 `node` 命令仅运行锁定 Electron package 的 installer，为当前平台下载并验证 runtime。首次 setup 需要访问该下载服务。

高成本 Desktop 入口在 active Bun 不匹配 1.3.14 时，于构建前失败。若 `PATH` 中另一 Bun 优先，使用本地安装的 1.3.14 binary 运行同一命令；`npx --yes bun@1.3.14 run smoke:source` 是用于源码证据的显式 fallback。

两个 client 目录有意使用独立 lockfile 与 install boundary。不要隐式解析依赖，也不要用其他 Bun 版本重新生成任一 lockfile。源码 launcher 重建当前 Java Product Host；初始 local-first surface 不要求单独安装 Maven 或 Provider credential。

workflow smoke 使用现有 `--host-only` assembly gate 构建一次当前 Java Host，再启动 Electron。所有 lifecycle scenario 随后使用该固定 runtime，包括 jlink JRE 与已解析 Provider graph；构建时间和启动时间分别报告。不构建 installer。
构建当前 Renderer 和 local-directory shell 后，用 `bun scripts/smoke-source-app.ts --renderer-crash` 单独验证 Renderer crash recovery。它共享完整 workflow 的断言，但不等于完整验收。添加 `--source-launcher` 显式测试 Maven-on-launch 开发路径；其启动耗时包含 Maven，不可与 bundled Host 启动耗时比较。
设置 `LONGO_DESKTOP_SMOKE_KEEP_ROOT=1` 保留隔离 workspace 与 Host assembly 用于诊断。

依赖变更后从本目录运行 `bun run update:lock`。它用 npm 按 major version 解析 overrides，并将结果导入 Bun lockfile。使用 `bun install --frozen-lockfile` 安装已提交 graph。

## 发布边界

为匹配的 Maven 与 Desktop 版本创建 GitHub Release。附加已签名 installer 时显式选择其 tag：

```bash
gh workflow run desktop-platform.yml --ref v0.1.0-alpha.1 -f publish_installers=true
```

workflow 在签名及上传前将 tag 与 workflow commit 比较。macOS 需要签名和公证凭据，Windows 需要签名证书，Linux 构建 AppImage 与 DEB。workflow 将 installer、blockmap、updater manifest 及 `SHA256SUMS` 加入已有 release。启用 immutable releases 时，在 release 为 draft 时上传 assets，再发布。

updater 遵循当前应用 channel：alpha/RC build 可接收另一 prerelease；stable build 永不主动选择 prerelease。Desktop 独有 **Settings → App updates** 页面无需网络即可显示已安装版本，仅在用户显式操作后检查 release feed。应用可用更新需第二次确认，并在 Java projection 报告 running、cancelling、approval-waiting 或 question-waiting Product work 时禁用。发布机制与 Electron 不拥有或复制 Session、Run 或 Agent 状态。native **Help → Check for Updates…** 菜单打开或重新定位同一页面，包括 Settings 已打开时；它不实现第二 updater，也不绕过 admission 检查。

源码自用采用 `Longo Code Dev` 作为 Electron 内部名称，使默认 profile 与 packaged `Longo Code` 应用隔离。原始 upstream `Electron.app` bundle 在 macOS 仍可能显示为 `Electron`；只有 packaged product 是 OS identity 证据。

### 选择 Desktop profile

打包启动使用 `Longo Code` profile；开发启动使用 `Longo Code Dev`。选择其他 profile 时在启动传入 `--user-data-dir=/absolute/path`。使用另一 build 打开同一 workspace 前，关闭此前应用及其 Product Host。

切换 build 前备份 workspace 和 profile。使用产生未完成文件变更的 build 完成或恢复这些变更。首次启动时，恢复 task 前检查 project、session 和 worktree binding。不同应用 identity 使用 OS credential store 时，操作系统可能要求授权或新的 provider key。

对 OpenAI-compatible gateway，打开 **Settings → Model provider**，为完整 HTTPS Base URL（含 path）输入 key。旧 Desktop 版本为 provider 保存 key 而未记录 endpoint。针对预期 URL 输入一次该 key；Desktop 保持旧文件不变。若使用环境 key，在启动 Desktop 时同时设置 `OPENAI_COMPATIBLE_API_KEY` 和匹配的 `LONGO_BASE_URL`。

若启动识别 active Provider credential 无法解密或 OS credential backend 不可用，则打开现有 setup 流程，保留 Provider、model 和 endpoint。用户必须显式重新输入 key。取消将退出，不改变存储的加密值；成功保存允许一次重启，第二次失败时关闭并显示明确错误。这是恢复提示，不是自动迁移或复制 Keychain item。模拟边界测试覆盖 handoff；实际 OS storage 和签名应用升级行为仍需平台验证。

打包应用 ID 为 `io.github.ohyusu.longo.code`。Linux 安装 `io.github.ohyusu.longo.code.desktop`，使用相同 reverse-DNS window identity 及 `longo-code` executable。源码开发使用独立 `.dev` window identity。使用固定 electron-builder 26 配置。

Renderer 在 sandbox 中，由 `longo code --web` 使用的同一个仅 loopback Java Product Host 提供服务。Desktop IPC 只接受精确当前 `127.0.0.1:<random-port>` origin 的自有顶层 frame。一次性 bootstrap capability 保留在 URL fragment，转为 HttpOnly process session，永不通过 Electron IPC 或 App Protocol 转发。该 session 使用与 Java process lifetime 匹配的非持久 Electron partition。Chromium permission 默认拒绝；仅允许精确当前顶层 Renderer 中用户发起、经清理的 clipboard write；嵌入 webview 在 attachment 前拒绝。
打包目录及 installer build 始终使用 release-mode `safeStorage` 路径。Packaged smoke test 只在其可丢弃 profile 内使用 Chromium macOS mock keychain，使重复 ad-hoc build 永不提示或修改开发者 login keychain。仅 owner 可访问的本地 credential envelope 限制于显式标记的源码或 `package:local-dir` 自用运行，永不进入 `package:dir` 或 installer。`package:local-dir` 是受支持未签名 macOS `.app` 路径：由于 ad-hoc signature 无稳定 Keychain identity，在该 app 的 user-data 目录写入一份 provider-bound mode-`0600` credential envelope。它不生成 installer，禁止分发。验证 gate 拒绝 native Node addon。Java 已拥有的 capability 必须保留在 Java。

macOS 上关闭最后一个产品窗口时隐藏窗口，不销毁 Renderer 或其已认证连接。因此执行中的 Java-owned task 可继续，并展示 native attention notification。激活通知恢复同一窗口；当所有新的 attention fact 都属于一个 task 时，返回精确 Java-projected Session。native 通知内容永不包含 task title、workspace path、command、file name 或 prompt。Electron 仅往返一个有界 opaque Session ID；共享 Renderer 在使用既有 task/project 导航路径前，针对当前 Java projection 重新解析它。聚合多 task 通知保持导航中立。激活 Dock icon 恢复同一窗口。显式 Quit 仍在退出前结算 Java Host。Windows 和 Linux 保留各自 native close-and-quit 行为，直到产品提供一等、可发现的 background Host surface。

native Navigate menu 通过标准 `CommandOrControl+K` accelerator 暴露既有全局 Command Center。Electron 仅发送 typed `open-command-center` intent；共享 Renderer command registry 仍是 availability、search、task/file result 和 dialog state 的唯一 owner。

Chromium Renderer crash、out-of-memory 或异常退出时，每滚动一分钟最多自动 reload 三次。Java Host 不重启，保持权威；replacement Renderer 通过 App Protocol replay/resync 重建同一 task。主动终止、启动或完整性失败、重复 crash 和无响应但仍存活 Renderer 保留显式 native recovery choice，而非进入 reload loop。

Packaged build 直接启动 bundled jlink Java runtime 和 Java Product Host 入口。不包含或调用独立 terminal、Bun 或第二 Agent runtime。因此 Desktop 与 Browser Host 解析相同 Java-owned 非秘密配置及系统 credential boundary。
缺失配置时打开 sandboxed 首次运行窗口，该窗口由固定、standard-and-secure 的 `longo-onboarding://app/` origin 提供。Electron Main 仅接纳 packaged HTML、CSS 及两个 JavaScript asset，因此 hardened product 不需恢复宽泛 `file://` 权限或暴露任意 filesystem protocol。
在本地配置及安全 credential-presence 检查结算前，form 报告 loading 并禁用所有配置控件；迟到 hydration 不会覆盖用户已开始输入的 provider choice 或 key。本地读取失败使控件保持锁定，并通过同一 single-flight hydration path 提供显式 Retry；quit 和语言切换仍可用。若键盘或指针尚未占用页面，成功 hydration 将 focus 置于缺失 API-key 字段，失败将 focus 置于 Retry。后台启动保留该 focus intent 直到窗口 active，不抢占 OS focus。
Packaged lifecycle gate 启动这个精确首次运行 surface，而非仅检查 `app.asar` 中存在文件。Workbench Settings 提供相同控件。bundled DeepSeek pack 将当前 `deepseek-flash`（DeepSeek V4.1 Flash）、保留的 `deepseek-v4-flash` 与 `deepseek-v4-pro` 作为显式 model choice，不接受任意 Renderer-supplied model ID。新 credential 通过顶层 frame fence 的 preload call 进入 Electron `safeStorage`：macOS Keychain、Windows DPAPI 或 Linux libsecret/KWallet。仅加密 envelope 写入 Electron 私有 `userData` 目录。Linux `basic_text` 及未知 backend fail closed。Key 永不放入 argv、log、Product config、App Protocol、Renderer persistence 或 Agent Session state，已有值永不读回 Renderer。仅展示配置、检查或移除加密 envelope 不初始化或解锁 OS credential backend。Electron Main 仅在用户保存新 key 或构建 Java Host 环境时访问它。移除 credential 时先终止仍持有旧进程环境的 Java Host，再显示 setup。

修改默认 model 或 reasoning effort 属于显式 Product restart，不是 workspace switch。共享 Renderer 仅在无 Java-owned task running 或等待 interaction 时接纳 restart；绝不为应用未来 task 默认值而静默中断 active work。Electron 持久化配置与 credential，但不检查 Session 或 Run 状态。Renderer 从 Java projection 作 Product-level admission decision，再调用既有 thin-shell restart bridge。

仅源码本地测试时，设置 `LONGO_PRODUCT_LAUNCHER` 为完整 `longo` Product executable。`LONGO_HOST_LAUNCHER` 仍是直接 Java Host 开发 fallback；然后运行 `bun start`。Packaged build 忽略两个开发 override，bundled Java Product Host 缺失时 fail closed。仓库自有源码 launcher 在启动 Java 前重建当前 reactor，使该路径无需组装 release bundle 即可确定性运行。当前 Renderer 不能静默连接本地 Maven repository 中陈旧 App Protocol bytecode：

```bash
LONGO_HOST_LAUNCHER="$PWD/../../../scripts/run-source-web-host.sh" bun start
```

`LONGO_EXECUTION_MODE` 选择 `local`（默认）或 `managed`。Managed 源码启动时，在上述命令前设置它，并将 `LONGO_MANAGED_CONFIGURATION_FILE` 设置为已有 owner-private Product configuration。源码 launcher 选择 `ManagedSessionProductHost`；该 Host 连接已有 Managed Session service，不创建第二数据库 admission 或 execution authority。

要在 Desktop distribution 包含 Managed 选择，用 `LONGO_EXECUTION_MODE=managed bun run package:prepare` 构建。assembly 检查实际 JDK 21+ runtime、Managed/Service/Client/PostgreSQL class 和 SBOM 条目，再在 `EXECUTION_MODES` 记录 `local` 加 `managed`。local-only bundle 拒绝 Managed 选择。已配置 workspace worker 使用独立 JDK 17。配置路径保留在 Java process environment，永不放入 Renderer configuration 或 JVM argument。

启动前通过现有 Managed deployment 流程准备原 service、Release、catalog 和 worker configuration。Browser access 复用 Desktop Java Web Host。[Managed 安装指南](../../../packaging/managed/README.zh.md)记录固定 package entry 及显式准备/资格边界。不迁移未发布原型 catalog。

仅源码 Product management 检查允许最多 60 秒，因为 launcher 首先重建权威 upstream Java reactor；packaged check 保留 20 秒 Product 上限。stdout 和 stderr 均独立有界。源码 lifecycle acceptance 等待已渲染 onboarding 条件，不假定固定 IPC-to-DOM 延迟。

`bun start` 在 Electron 启动前重建共享 Web Renderer。源码 Java launcher 在发出 startup frame 前重建 upstream reactor 并刷新 Maven resources，避免旧 dependency bytecode 或旧 Renderer asset 进入 Desktop process。

运行 `bun run smoke:source` 执行可丢弃、非 packaged Desktop lifecycle gate。它启动当前 Electron Main、当前共享 Renderer 及当前 Java source Host，使用隔离 Electron profile、workspace、Session directory 和 Product state file。日常 Coding loop 前也组装真实 Product launcher，采用 Desktop packaging 相同的完整 `runtime/jre`、`runtime/lib` 和 `runtime/bin` 布局，然后驱动首次运行 Onboarding 经历 rejected、temporarily unavailable 和 READY `/models` response。验证确定性失败保留 retry state、暂态失败暴露显式 offline continuation，而 READY 交接至 Java Host-backed 共享 Renderer。永不联系真实 Provider。源码专用 credential canary 位于 owner-private 可丢弃 profile；release package 保留加密 OS credential boundary。Packaged lifecycle evidence 仍是后续独立 gate，不能以陈旧 release 替代当前源码产品证据。仅首次运行边界变化时运行 `bun run smoke:onboarding-source`。其确定性 hydration barrier 证明本地读取结算前控件锁定，强制首次读取失败，执行可见 Retry，并证明仅第二次读取成功后才启用控件。不依赖任意 IPC 延迟。

使用 `bun run smoke:workflow-source` 运行 Coding/recovery suite，不重建 onboarding distribution；或附加 `--project-task-switch` 单独测试该场景。两个入口均在启动前 type-check script 并重建 Renderer/Main；单独场景不等于完整验收。`LONGO_DESKTOP_SMOKE_TRACE=1` 流式输出固定 progress label，不转发 Host credential 或原始输出。日常 workflow 打开前台窗口；视觉验收期间保持桌面解锁。Navigation sampling 在开始计时前检查页面 visibility。所有启动保留 Chromium 默认 background throttling。Navigation timing 要求 frame callback 以及之后具有精确 selection 的 task；deadline 不能替代 paint sample。

进行 Product state 视觉审查时，在 `http://127.0.0.1:4173` 启动共享 Vite Renderer，然后运行 `bun start:fixture` 或 `bun start:fixture approval-long`。它在真实 Electron window 和 preload bridge 中打开现有 Web fixture，不启动第二 Agent runtime。此 seam 对 workspace 和 Product configuration mutation 只读。仅对未打包 app 可用，接受精确 `127.0.0.1` HTTP origin 和有界 fixture name，packaged product 完全忽略它。

Packaged smoke 使用 bundled launcher 及 jlink runtime 验证 cold start、idle/active Java Host failure、活动 Run 期间 Renderer failure 及 macOS close-to-background retention。还在一个 project 创建已结算 task，切换第二 project，从非活动 Java-owned project catalog 打开精确 task，证明恢复同一 Session 而不 redispatch Provider turn。在 Provider stream 期间杀死 Java 必须将持久 task 恢复为 `RECOVERY_REQUIRED`；产品不得重派不确定 Provider call，且仅用户操作可准备 safe-resume branch。同一 gate 也在无系统 JDK 或 Node 时直接启动 packaged `longo code --web --no-open` 入口，再验证共享 Renderer、本地 CSP、one-shot bootstrap session 及 replay rejection。
