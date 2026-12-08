# 文档与双语维护

[English](LOCALIZATION.md) | 简体中文

Longo 在仓库中同时维护英文和简体中文文档。新增页面默认使用英文。修改技术说明时，应在同一个 pull request 中更新两个版本，并对照源码、测试及版本化契约检查相关承诺。

## 文件布局

使用同目录文档对：英文为 `NAME.md`，简体中文为 `NAME.zh.md`。适用于根目录 README、指南、架构、参考文档及公开模块和示例说明。保留既有相对路径，不重复源码示例、schema、生成的 API 清单或第三方许可证声明。中文文档可直接链接共享源码文件。

每对文档在标题后提供互相跳转的语言链接：

- 英文：`English | [简体中文](LOCALIZATION.zh.md)`
- 中文：`[English](LOCALIZATION.md) | 简体中文`

文档索引及双语页面之间的链接应指向对应语言，包括独立分发包中指向 GitHub 主干的链接。链接目标语言的标题锚点，或链接到文档本身。每篇维护中的文档还必须能从对应语言的根 README 沿相对链接到达，避免阅读当前源码版本时跳到其他版本。不得使用未翻译的占位页。

## 编写与审查

文档面向读者要完成的任务，而不是记录项目开发过程。教程帮助读者跑通一个示例，指南说明如何操作，参考文档列出准确的行为、限制和错误，架构文档解释设计原因和取舍。

- 先告诉读者能做什么。按需要说明前置条件、可运行的示例、预期结果以及下一步。
- 用直接的句子和常见词语。项目特有概念首次出现时解释含义，代码中保留准确的 API 名称。不写架构口号、内部里程碑编号，也不要反复说明测试不能证明什么。
- 在限制会影响读者决策的位置说明它。例如，外部写入结果未知时，先用原键核实结果再考虑重试。安全、兼容性与恢复方面的承诺仍须准确，不能为了缩短篇幅删除必要的警告。
- 中文和英文分别采用自然的表达方式，完整保留前置条件、限制、失败行为和支持版本等技术含义，不必照搬原文句式。
- 保留公共 API 标识、Maven 坐标、文件路径、环境变量、命令、代码块、wire 字段、枚举值、样例输出及数值阈值。
- 优先使用指向同语言页面的相对链接。标题翻译不同的情况下，链接目标语言的真实锚点，或链接到文档本身。
- 保持唯一事实来源：源码、经过测试的契约和仓库内 schema。任何语言版本都不得作出超出实现的声明。
- 统一使用以下术语。普通叙述遵循各自语言的习惯，API 和协议标识保持原样。

| 英文 | 简体中文 |
|---|---|
| Agent | Agent（智能体） |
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
| Effect | Effect（外部操作或其执行记录，按上下文） |
| Admission | 准入 |
| Dispatch | 派发 |
| Reconciliation | 核验 |
| Authority | 权限；或负责决定和保存事实的组件（按上下文） |
| Evidence | 证据 |
| Unknown outcome | 结果未知（`UNKNOWN`） |
| Developer Preview | 开发者预览版 |

## 验证与同步

运行已有链接和术语验证，再运行双语验证：

```bash
python3 scripts/verify-documentation.py
python3 scripts/verify-documentation-localization.py --report
```

双语清单保存每个已审查版本的内容摘要。脚本检查两种语言是否齐全、能否互相跳转、章节和代码块是否一致，以及页面链接和标题锚点是否有效。每篇维护中的文档还必须能从对应语言的根 README 沿同语言链接到达。修改并审查两个版本后，更新对应文档的摘要：

```bash
python3 scripts/verify-documentation-localization.py --record docs/architecture/README.md
python3 scripts/verify-documentation-localization.py
```

摘要一致只说明审查后的文本没有改变。更新摘要之前，请将中英文说明与相关源码、测试和契约核对；如果修改了示例操作步骤，还需要实际运行示例。[第一个真实模型接入指南](guides/FIRST_MODEL.zh.md)在 CI 中有可执行回归检查：直接编译文档里的 Maven 和 Java 示例，使用本地测试模型服务验证成功与响应截断场景。修改该指南后，可执行 `python3 scripts/verify-first-model-guide.py`（JDK 17+、Maven；已有依赖缓存时可加 `--offline`）。

完整双语发布检查：

```bash
python3 scripts/verify-documentation-localization.py --require-complete
```

默认检查、CI 和源码发布检查均要求完整双语覆盖。源码打包还会对解包后的内容再次执行两项文档检查。新增或修改文档时，在同一次变更中更新两个版本及摘要。历史遗留清单必须为空。

第三方声明、机器可读的 schema、生成的 API 清单、测试数据、可执行技能指令和仓库模板由两个版本共用。只翻译这些文件周围的说明，不改动文件本身。
