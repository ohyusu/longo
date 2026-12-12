# Longo Code 产品与架构

[English](LONGO_CODE.md) | 简体中文

Longo Code 是本地优先的软件开发任务工作台。Desktop、Browser 和 Terminal 提供操作入口，
Java Product Host 负责真实的 Agent 执行、工作区权限和交付状态。

## 工作流程

选择项目和模型后，创建任务，让 Agent 执行开发工作。需要审批时先核对操作内容，完成修改后查看差异、运行检查，再决定是否交付。可以重新打开已有任务；能否继续执行取决于原会话、运行状态、工作区归属和当前权限。

## 模块职责

| 模块 | 职责 |
|---|---|
| Kernel / Harness | 模型与工具循环、能力装配、会话和预算 |
| Product Host | 项目、任务、工作区、执行、审批、恢复和交付的业务事实 |
| App Server | 版本化协议、typed intent、事件和状态投影 |
| Web / Desktop | 共享界面；Desktop 负责本地进程与平台集成 |
| Terminal | 通过同一协议提供命令行交互 |

实际执行结果、审批状态及 Git 交付结果由 Java Host 提供。协议见
[App Server 协议](../reference/APP_SERVER_PROTOCOL.zh.md)，运行边界见
[Product Host](../reference/PRODUCT_HOST.zh.md) 和[架构规范](../architecture/README.zh.md)。

## 工作区与交付

- 普通任务使用已授权的工作区；隔离任务从已提交的 HEAD 创建独立 Git worktree，不会自动复制原工作区未提交的文件。
- 工具执行、Git 修改和交付遵守宿主权限与明确的审批边界。Git Push 默认不强制覆盖远端。
- 如果无法确认外部操作是否完成，保留原操作标识和未知状态，先核实再决定是否重试。
- 归档任务不等于永久删除；工作树清理只针对确认属于该任务的资源。
- 变更审查使用原始工作区与有界证据。终端输出由 Host 管理，关闭面板不代表结束进程。

## 工作区与数据目录

切换使用同一工作区的 Desktop 或 Product Host 实例前，先完成未结束任务的恢复、备份工作区并退出原实例。使用不同锁目录的进程可能分别取得同一工作区的写权限。

Desktop 默认使用 Longo 用户数据目录，也可通过 `--user-data-dir` 指定绝对路径。单独运行 Product Host 时可设置 `LONGO_CONFIG_DIRECTORY`、`LONGO_SESSION_DIRECTORY` 和 `LONGO_PRODUCT_STATE_FILE`。更换数据位置前备份私有配置与会话，并在副本上核对项目、会话、模型配置和工作区归属。目录位置与权限要求见[Product Host 文档](../reference/PRODUCT_HOST.zh.md)。

## 安装与安全

从[项目 README](../../README.zh.md)获取启动和构建说明。
模型凭据通过 Host 管理，客户端不拥有运行时密钥或权限。不同操作系统的安全存储和沙箱能力
需要独立验证。详见[威胁模型](../reference/THREAT_MODEL.zh.md)。

Windows 原生环境支持规划模式，可读取项目并生成方案。该模式在所有审批策略下都由命令执行层拒绝调度。

创建新任务记录之前，Java Host 检查已配置 OCI 运行器的宿主文件系统和可执行文件。未配置 OCI 时，`REQUEST_APPROVAL` 和 `AUTO_REVIEW` 下的编码任务需要本地沙箱，使用 macOS Seatbelt 或 Linux bubblewrap。Windows 原生环境无法提供这一命令隔离方式。未配置 OCI 时，`FULL_ACCESS` 选择不隔离的宿主进程执行。打开运行器时还会再次核对执行环境。平台资格验证还需要桌面实包测试。

桌面实包测试先检查首次配置界面能否打开、渲染进程能否启动，以及关闭应用后 Java 进程是否退出，然后才提交任务。各版本的结果见 [Desktop 平台验证中的 Windows 作业](https://github.com/ohyusu/longo/actions/workflows/desktop-platform.yml)。

在限制非特权用户命名空间的 Ubuntu 验证机上，桌面测试仅为本次解包的 Electron 可执行文件加载临时 AppArmor 配置，使 Chromium 能启用沙箱，命令退出后即移除配置。该测试验证解包应用的运行情况。在发行版默认策略下启动已安装的 DEB 或 AppImage，还需单独验证。

Longo Code 仍为 Developer Preview。源码运行、模型效果、签名安装包和生产部署资格
分别属于不同验收范围。当前版本不承诺任意远程工作区、所有模型与工具组合或自动化生产交付。
发行和平台支持以实际验证为准，见[发布标准](../reference/RELEASE_CRITERIA.zh.md)。
