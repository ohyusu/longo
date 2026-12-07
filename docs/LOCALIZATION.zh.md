# 文档与双语维护

[English](LOCALIZATION.md) | 简体中文

Longo 在源码仓库内维护英文和简体中文版本。新文档默认使用英文。技术事实修正应在同一次变更中同步两个版本；真实实现、测试和版本化契约仍是权威事实来源。

## 文件布局

使用同目录文档对：英文为 `NAME.md`，简体中文为 `NAME.zh.md`。适用于根目录 README、指南、架构、参考文档及公开模块和示例说明。保留既有相对路径，不重复源码示例、schema、生成的 API 清单或第三方许可证声明。中文文档可直接链接共享源码文件。

每对文档在标题后提供互相跳转的语言链接：

- 英文：`English | [简体中文](LOCALIZATION.zh.md)`
- 中文：`[English](LOCALIZATION.md) | 简体中文`

文档索引及双语页面之间的相对链接应指向对应语言。链接目标语言的标题锚点，或链接到文档本身。不得使用未翻译的占位页。

## 编写与审查

- 完整翻译技术含义，包括前置条件、限制、失败语义、版本资格和不保证的行为。直译妨碍理解时采用自然表达。
- 保留公共 API 标识、Maven 坐标、文件路径、环境变量、命令、代码块、wire 字段、枚举值、样例输出及数值阈值。
- 优先使用指向同语言页面的相对链接。标题翻译不同的情况下，链接目标语言的真实锚点，或链接到文档本身。
- 保持唯一事实来源：源码、经过测试的契约和仓库内 schema。任何语言版本都不得作出超出实现的声明。
- 统一使用以下术语。在 API 和协议语境中保留大写标识。

| 英文 | 简体中文 |
|---|---|
| Agent | Agent / 智能体 |
| Kernel | 内核 |
| Harness | Harness（运行编排层） |
| Session | 会话 |
| Turn | 轮次 |
| Step | 步骤 |
| Provider | 模型提供方（Provider） |
| Host | 宿主（Host） |
| Capability | 能力 |
| Governance | 治理 |
| Durable execution | 持久执行 |
| Managed application | 托管应用 |
| Effect | 效果（Effect） |
| Admission | 准入 |
| Dispatch | 派发 |
| Reconciliation | 核验 |
| Authority | 权威归属 / 权限（按上下文） |
| Evidence | 证据 |
| Unknown outcome | 结果未知（`UNKNOWN`） |
| Developer Preview | 开发者预览版 |

## 验证与同步

运行已有链接和术语验证，再运行双语验证：

```bash
python3 scripts/verify-documentation.py
python3 scripts/verify-documentation-localization.py --report
```

双语清单记录每对文档经审查的精确内容。验证器要求完整双语覆盖、双向语言链接、一致的章节结构与代码块、有效标题锚点的同语言页面链接，并拒绝已登记文档对未经确认的修改。共同审查两种语言后，仅登记本次审查的文档对：

```bash
python3 scripts/verify-documentation-localization.py --record docs/architecture/README.md
python3 scripts/verify-documentation-localization.py
```

记录摘要并不能证明翻译准确。审查者必须对照当前源码与测试核对技术语义。不要仅为让 CI 通过而登记文档对。

完整双语发布检查：

```bash
python3 scripts/verify-documentation-localization.py --require-complete
```

默认检查与 CI 均强制完整覆盖。历史遗留清单必须保持为空；新增维护文档必须包含两个语言版本。在同一次变更中更新两页并登记摘要。

第三方声明、机器可读 schema、生成的 API 清单、测试 fixture、可执行技能指令和仓库模板不作为独立公共文档翻译。应翻译围绕这些输入的说明，而不是底层输入本身。
