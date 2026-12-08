# 支持

[English](SUPPORT.md) | 简体中文

Longo 目前是开发者预览版。项目通过 GitHub 尽力提供支持，暂不承诺服务级别（SLA）或生产环境可用性。

## 在哪里提问

- **可复现的缺陷：** 在 [GitHub issue](https://github.com/ohyusu/longo/issues) 中提供下述信息。
- **功能建议：** 先搜索已有 issue，再说明你想解决什么问题、需要怎样的行为。重大公共 API 或架构改动应先讨论再实现。
- **安全漏洞：** 不要提交公开 issue。按照 [安全政策](SECURITY.zh.md) 使用 GitHub 私密漏洞报告（若可用）。

目前没有单独的实时聊天或支持渠道。请在 GitHub issue 或 pull request 中讨论，以便其他开发者查阅。

## 需要提供的信息

报告问题时，请提供：

- 提交号或版本；
- JDK 版本、操作系统及架构；
- 实际执行的命令或最小复现程序；
- 预期行为和实际行为；
- 必要的日志、异常信息或事件序列；
- 是否涉及模型服务、数据库、容器运行时或可选 Maven profile；如果 Longo Code 无法启动任务，还请提供所选审批策略及命令运行器（不要包含凭据）；
- 失败前是否可能已经调用外部工具。

提交前删除凭据、提示词、模型对话记录、工具参数、会话数据等敏感信息。如果外部请求已经发出，客户端超时或取消不代表业务操作失败。写入结果可能为 `UNKNOWN`，请先核实原操作，再决定是否重试。

## 相关文档

- [快速开始与模块介绍](README.zh.md)
- [文档导航](docs/README.zh.md)
- [运维手册](docs/reference/OPERATIONS_RUNBOOK.zh.md)
- [能力与限制](docs/reference/CAPABILITY_COMPOSITION.zh.md)
- [兼容性策略](docs/COMPATIBILITY_POLICY.zh.md)
