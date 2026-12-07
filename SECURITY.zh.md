# 安全政策

[English](SECURITY.md) | 简体中文

Longo 处于 Developer Preview 阶段。使用敏感数据或执行外部可见操作之前，应评估实际部署中的边界。Longo 不提供通用沙箱或恰好一次执行保证。

## 报告漏洞

如果已启用，请使用 [ohyusu/longo 私密漏洞报告](https://github.com/ohyusu/longo/security/advisories/new)。如果不可用，请向维护者索取私密联系渠道，不要在公开 issue 中披露漏洞细节。

提供受影响的版本或提交、最小复现程序、影响及已知缓解措施。不要公开发布凭据、漏洞利用载荷、模型对话记录、Tool 参数或 Session 数据。

## 运行时与部署边界

- Tool schema、限制与精确调用准入在 Host handler 执行前检查。策略或审批不会将 handler 与 JVM 权限隔离。
- 进程内扩展能够访问 Host 的文件系统、网络和凭据。对于低信任代码，使用独立验收的进程、容器或操作系统隔离边界。
- Code runtime 为 `run_command` 提供可选的 Docker/Podman 边界。需要摘要固定的镜像和明确的 Host 策略，Provider 凭据保留在 Host，未确认的清理视为 `UNKNOWN`。读取、搜索、补丁等 handler 不会自动进入该容器。验收仅针对实际使用的引擎、平台和任务。
- 远端上下文、Skills 和协议元数据不能授予本地权限。Host 选择精确的工具绑定并授权精确调用。
- JSON、完整 Provider response、流聚合、事件 replay、Session store 及 Skill package 都有输入和保留上限。应用及自定义适配器必须保留这些约束。
- File Session 和文件 attestation 未加密。其目录和运行标识需要 Host 级访问控制与保留策略。文件存储不是分布式外部效果 journal。
- 派发后的超时或取消可能使 Provider 或 WRITE 的结果未知。决定是否重试之前应核验原操作；客户端观察失败不能证明回滚或未执行。
- 事件属性和内置指标默认避免原始载荷，但自定义元数据、适配器和导出的诊断信息仍需单独进行数据审查。不要将凭据或个人数据写入名称或关联 ID。

[威胁模型](docs/reference/THREAT_MODEL.zh.md) 记录维护中的风险边界。[运维手册](docs/reference/OPERATIONS_RUNBOOK.zh.md) 涵盖遏制、调查和恢复。[架构索引](docs/architecture/README.zh.md) 定义架构职责归属。

## 评测工具与第三方许可证

可选评测工具可能引用具有独立许可证的外部任务镜像和评测器代码。上游仓库根许可证不覆盖文件级归属声明。

外部评测材料不属于 Longo 的许可证授权范围。使用前应审查适用的声明与限制。

评测方法及限制见 [HarnessBench](docs/reference/HARNESSBENCH.zh.md) 和 [评测工具](evals/code/README.zh.md)。

## 开发和发布检查

仓库定义了依赖、许可证、CodeQL、OSV 和发布制品检查。审查候选版本时应核对实际检查结果。发布证据必须包含当前依赖和许可证清单、校验和、来源证明，以及适用的 Java、Node/Electron 与 Chromium 第三方声明。历史通过日志不能替代当前安全审查。

托管工作流仅在公开仓库使用标准 GitHub 托管运行器。依赖审查检查拉取请求，OSV 扫描主干和发布标签。Java CodeQL 在普通变更及安全工作流中检查独立 SDK 构建；完整 Java 分析还覆盖 CompileFlow 集成和 Managed 产品，在发布标签、每周安全检查或手动触发时执行。JavaScript 和 TypeScript 分析也覆盖普通变更。标签制品使用 GitHub 面向公开仓库提供的来源证明服务。

私有仓库使用相同的本地测试、依赖清单及许可证验证，不依赖付费托管功能。工作流被跳过不能计为检查通过。发布资格要求实际适用的扫描与来源证明结果，不能用历史结果代替，也不能降低门槛。

这些检查是审查的补充，不能证明部署已隔离或全部依赖均安全。在公开发布建立版本支持策略前，安全修复面向当前开发分支。
