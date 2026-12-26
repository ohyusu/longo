# 贡献 Longo

[English](CONTRIBUTING.md) | 简体中文

Longo `0.1.0-alpha.1` 是开发者预览版。欢迎修复缺陷、改进文档，以及针对实际使用场景提出改进。

## 开始之前

报告缺陷或提出新功能前，先搜索已有 issue。报告缺陷时，请提供提交号或版本、JDK、操作系统及架构、最小复现程序、预期结果和实际结果，以及必要的日志或事件。提交前删除凭据、提示词、工具参数和会话数据。

如果要修改公共 API、架构或重要行为，先开 issue 讨论。小型修复和文档改进可以直接提交 pull request。缺陷和安全问题的反馈方式见[支持说明](SUPPORT.zh.md)。

## 开发基线

- 默认 SDK 使用 JDK 17+；Desktop 源码启动器和 Managed 产品需要 JDK 21+ 及[配套的 CompileFlow 依赖](integrations/compileflow/README.zh.md)；
- 仓库内置 Maven Wrapper（Maven 3.9.13），常规 SDK 构建无需单独安装 Maven。验证独立应用能否使用发布制品时，需要另外安装 Maven；
- 第一方 TypeScript、Web 或 Desktop 变更使用 Bun 1.3.14；Desktop 和 Web 工具还需要 Node.js 22.12.0+。使用各客户端目录内的锁文件，不要用不同 Bun 版本重新生成；
- 仓库及离线发布检查需要 Git、Python 3.9+ 和 ripgrep（`rg`）；其他发布工具见[发布指南](docs/RELEASING.zh.md)；
- 默认测试使用固定的测试数据，不需要模型 API 密钥；首次下载依赖需要网络或已有的本地缓存。

运行与改动有关的检查。只修改文档叙述时，运行两项文档检查；修改示例步骤或代码时，还要运行受影响的示例。Java 变更需要相关模块测试及默认构建，内核变更还需要覆盖率检查。CI 会在 pull request 上执行完整的适用检查。

| 变更范围 | 命令 |
|---|---|
| 默认 Java 构建 | `./mvnw -B -ntp verify` |
| 单模块及其依赖 | `./mvnw -B -ntp -pl :artifact-id -am test` |
| 格式检查 | `./mvnw -B -ntp spotless:check` |
| Java 格式化行为检查 | `python3 scripts/verify-java-formatting.py` |
| 文档 | `python3 scripts/verify-documentation.py` 和 `python3 scripts/verify-documentation-localization.py` |
| 仓库边界 | `sh scripts/verify-repository-boundaries.sh` |
| 覆盖率 | `./mvnw -B -ntp -Pcoverage verify`，再执行 `sh scripts/check-kernel-coverage.sh` |
| 共享 Web 渲染器 | `cd product/clients/web && bun install --frozen-lockfile --ignore-scripts && bun run verify` |
| Electron Desktop 外壳 | `cd product/clients/desktop && bun install --frozen-lockfile --ignore-scripts && bun run verify` |

Java 格式检查目前只处理行尾空白和文件末尾换行。编辑时请沿用原有缩进和折行方式。

PrinceOfSpace 2.2.0 曾改变带转义字符的 Java 字符串的实际运行值，因此暂不启用结构化格式化。回归测试使用根 POM 的实际格式配置，分别编译并运行格式化前后的临时 Java 程序，对比转义 JSON、反斜杠、Unicode、文本块和字符字面量的 UTF-16 值。CI 在各受支持的 JDK 上执行此测试，今后启用其他结构化格式化工具前也必须通过。格式检查不改变编译及测试行为。

如果修改内核或跨模块运行行为，运行 CI 使用的覆盖率和文档检查：

```bash
./mvnw -B -ntp -Pcoverage verify
sh scripts/check-kernel-coverage.sh
python3 scripts/verify-documentation.py
python3 scripts/verify-documentation-localization.py
```

Testkit 生成的内核汇总覆盖率报告要求至少 80% 的行覆盖率和 70% 的分支覆盖率。默认的 `./mvnw -B -ntp verify` 不检查这两个阈值。

如果修改公共 API、依赖或打包逻辑，还要构建制品并运行 CI 使用的发布检查：

```bash
./mvnw -B -ntp -Prelease-artifacts clean package -DskipTests
sh scripts/verify-release-candidate.sh
```

新增兼容性排除项前需审查迁移方案。完整流程见[发布指南](docs/RELEASING.zh.md)。

使用可选的 CompileFlow 集成时，先[构建固定版本的依赖](integrations/compileflow/README.zh.md)，其中包括 `com.alibaba.compileflow:compileflow-api:2.0.0-SNAPSHOT`，再执行：

```bash
./mvnw -B -ntp -Pcompileflow-integration verify
```

## 设计要求

1. 模型与工具之间的循环由 Longo 管理。模型适配器只负责调用模型，不执行工具，也不在内部再运行一套循环。
2. 校验模型输出、远端上下文和工具结果。无效的 schema 在派发前拒绝，无效的值不得进入业务处理函数或提交。
3. 如果模型或工具请求可能已经到达外部服务，超时或取消不代表操作没有执行。保留 `MODEL_OUTCOME_UNKNOWN` / `TOOL_OUTCOME_UNKNOWN`。
4. 保持 `longo-api` 仅依赖 JDK 且与协议无关。Spring、MCP、A2A、OpenTelemetry、存储和 CompileFlow 位于适配器。
5. 新增状态转换、失败分类或公共契约时，添加覆盖真实执行路径的测试，避免用大量 mock 绕过运行时。
6. 至少有两个实际调用者需要共享逻辑，或某项保证无法在局部实现时，再提取公共抽象。

公共 API 变更必须说明迁移影响、序列化和事件 schema 影响，以及为什么不能保持 package-private。包名应体现实际功能，而不是访问权限。仅用于项目内部跨模块协作的 public 类型应放在对应功能包中，并记录在 `scripts/unsupported-public-api-prefixes.txt`。

文档必须与当前实现一致。说明前置条件、预期结果及限制，链接可运行源码及同语言页面。修改独立模型接入教程时，使用 JDK 17+ 和 Maven 运行 `python3 scripts/verify-first-model-guide.py`；它使用本地测试服务，不调用真实模型。

英文与简体中文文档的工作流程、术语及审查检查见 [文档与双语维护](docs/LOCALIZATION.zh.md)。

## Pull request

保持变更聚焦并解释：

- 修复了什么问题，或改善了怎样的使用体验；
- 考虑的备选方案；
- 新增测试；
- 兼容性和依赖体积影响；
- 文档中需要更新的行为说明。

申请审查前确认：

- PR 包含一个逻辑变更并指出相关 issue；
- 行为变更有聚焦测试，用户可见变更更新 changelog 或解释无需更新的原因；
- 公共 API 变更描述迁移、兼容性、序列化和事件影响；
- PR 记录相关本地命令及其结果；
- 文档与示例匹配最终实现；
- 不包含生成输出、凭据或敏感 Provider/Session 数据。
