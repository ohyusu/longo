# Longo 文档导航

## 从哪里开始

| 需求 | 文档 |
|---|---|
| 构建、运行与模块介绍 | [项目 README](../README.md) |
| 理解架构与设计约束 | [架构索引](architecture/README.md) |
| 核对 Profile、Host 与预算的组合契约 | [能力组合与事实边界](reference/CAPABILITY_COMPOSITION.zh.md) |
| 企业接入 | [企业接入指南](reference/ENTERPRISE_ADOPTION.zh.md) |
| 理解 Longo Code 产品边界 | [产品与架构](product/LONGO_CODE.zh.md) |
| 核对发布门禁 | [Release Criteria](reference/RELEASE_CRITERIA.zh.md) |
| 执行 Coding、Cost、Causal、Chaos 评测 | [Evaluation Baseline](reference/EVALUATION_BASELINE.zh.md) |
| 发布制品 | [发布流程](RELEASING.md) |
| 处理运行故障 | [运维手册](reference/OPERATIONS_RUNBOOK.zh.md) |
| 评估安全边界 | [威胁模型](reference/THREAT_MODEL.zh.md) |
| API 与协议演进 | [兼容性策略](COMPATIBILITY_POLICY.md) |
| 参与开发 | [贡献指南](../CONTRIBUTING.md) |
| 获取支持或报告问题 | [支持说明](../SUPPORT.md) |

## 维护约定

架构规范定义职责和语义边界；模块契约定义具体行为、输入、输出、限制与失败语义；发布标准规定资格门禁。每项能力声明以当前实现和对应验证范围为准。

文档与源码应保持一致。修改后运行 `python3 scripts/verify-documentation.py`。
