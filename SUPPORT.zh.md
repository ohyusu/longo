# 支持

[English](SUPPORT.md) | 简体中文

Longo 处于 Developer Preview 阶段。社区支持尽力提供；项目目前不发布支持 SLA，也不承诺生产就绪。

## 在哪里提问

- **可复现的缺陷：** 在 [GitHub issue](https://github.com/ohyusu/longo/issues) 中提供下述信息。
- **功能或设计提议：** 先搜索已有 issue，再描述使用场景及涉及的正确性边界。重大公共 API 或架构工作应先讨论再实施。
- **安全漏洞：** 不要提交公开 issue。按照 [安全政策](SECURITY.zh.md) 使用 GitHub 私密漏洞报告（若可用）。

仓库目前未指定单独的实时支持或聊天渠道。重要决定应保存在可检索的仓库 issue 或 pull request 中。

## 需要提供的信息

有用的报告包含：

- 提交号或版本；
- JDK 版本、操作系统及架构；
- 精确命令或最小复现程序；
- 预期行为和实际行为；
- 最小相关日志、异常或事件序列；
- 是否涉及 Provider、数据库、容器运行时或可选 Maven profile；
- 失败发生前是否可能已派发外部 Tool。

发布前移除凭据、Prompt、模型对话记录、Tool 参数、Session 数据及其他敏感材料。派发后的超时或取消不应仅因客户端观察到失败就重试 WRITE；结果可能为 `UNKNOWN`。

## 自助参考

- [快速开始与模块介绍](README.zh.md)
- [文档导航](docs/README.zh.md)
- [运维手册](docs/reference/OPERATIONS_RUNBOOK.zh.md)
- [能力与限制](docs/reference/CAPABILITY_COMPOSITION.zh.md)
- [兼容性策略](docs/COMPATIBILITY_POLICY.zh.md)
