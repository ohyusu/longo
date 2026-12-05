# Longo Code 产品与架构

Longo Code 是本地优先的软件开发任务工作台。Desktop、Browser 和 Terminal 提供操作入口，
Java Product Host 负责真实的 Agent 执行、工作区权限和交付状态。

## 工作流程

选择项目，创建任务，配置模型，观察执行和审批请求，审查代码变更，运行检查，确认交付。
任务可以重新打开；执行恢复受原始会话、运行状态、工作区归属和权限约束。

## 模块职责

| 模块 | 职责 |
|---|---|
| Kernel / Harness | 模型与工具循环、能力装配、会话和预算 |
| Product Host | 项目、任务、工作区、执行、审批、恢复和交付的业务事实 |
| App Server | 版本化协议、typed intent、事件和状态投影 |
| Web / Desktop | 共享界面；Desktop 负责本地进程与平台集成 |
| Terminal | 通过同一协议提供命令行交互 |

客户端不得自行产生执行结果、审批资格或 Git 交付事实。协议见
[App Server 协议](../reference/APP_SERVER_PROTOCOL.zh.md)，运行边界见
[Product Host](../reference/PRODUCT_HOST.zh.md) 和[架构规范](../architecture/README.md)。

## 工作区与交付

- 普通任务使用明确授权的工作区；隔离任务从 committed HEAD 创建独占 linked worktree，
  不隐式复制源工作树的未提交文件。
- 工具执行、Git 修改和交付遵守宿主权限与明确的审批边界。Git Push 默认不强制覆盖远端。
- 未确认的外部操作保留原始身份和不确定状态，不能盲目重复执行。
- 归档任务不等于永久删除；工作树清理只针对确认属于该任务的资源。
- 变更审查使用原始工作区与有界证据。终端输出由 Host 管理，关闭面板不代表结束进程。

## 从已有开发版本切换

如果旧任务有未完成的文件变更，先在原版本中完成恢复并备份工作区。结束运行中的任务，
退出旧版 Desktop 和 Product Host，再用新版本打开同一工作区。
不同开发版本可能使用不同的工作区锁目录，同时运行会让两个进程分别取得同一工作区的写权限。

需要继续使用已有数据时，先备份私有配置和会话目录。Desktop 默认使用 Longo 的用户数据目录，
也可通过 `--user-data-dir` 指定原来的绝对路径。单独运行 Product Host 时，可显式设置
`LONGO_CONFIG_DIRECTORY`、`LONGO_SESSION_DIRECTORY` 和 `LONGO_PRODUCT_STATE_FILE`。
首次公开预览使用本版的数据格式。显式路径只选择数据位置。请使用备份副本核对项目、会话、
模型配置和工作区归属，确认可以读取后再继续任务。目录位置与权限要求见[Product Host 文档](../reference/PRODUCT_HOST.zh.md)。

## 安装与安全

从[项目 README](../../README.md)获取启动和构建说明。
模型凭据通过 Host 管理，客户端不拥有运行时密钥或权限。不同操作系统的安全存储和沙箱能力
需要独立验证。详见[威胁模型](../reference/THREAT_MODEL.zh.md)。

Longo Code 仍为 Developer Preview。源码运行、模型效果、签名安装包和生产部署资格
分别属于不同验收范围。当前版本不承诺任意远程工作区、所有模型与工具组合或自动化生产交付。
发行和平台支持以实际验证为准，见[发布标准](../reference/RELEASE_CRITERIA.zh.md)。
