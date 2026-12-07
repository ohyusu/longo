# 贡献 Longo

[English](CONTRIBUTING.md) | 简体中文

Longo 仍处于实验性的 `0.1.0-alpha.1` 阶段。贡献应使运行时更易理解，或强化有证据支持的正确性边界；功能数量本身不是目标。

## 开始之前

报告缺陷或提出功能之前先搜索已有 issue。缺陷报告应包含提交号或版本、JDK、操作系统和架构、最小复现程序、预期和实际行为，以及最小有用日志或事件序列。移除凭据、Prompt、Tool 参数和 Session 数据。

重大公共 API、架构或行为变更应先开 issue 讨论。小修复和文档改进可直接提交聚焦的 pull request。问题渠道和安全边界见 `SUPPORT.md`。

## 开发基线

- 默认 SDK 使用 JDK 17+；当前 Desktop 源码启动器和 Managed 产品依赖图需要 JDK 21+ 以及文档列出的配对依赖；
- 仓库内置 Maven Wrapper（Maven 3.9.13），常规 SDK 构建无需单独安装 Maven。独立发布消费者验证使用显式安装的 Maven 可执行程序；
- 第一方 TypeScript、Web 或 Desktop 变更使用 Bun 1.3.14。使用各客户端目录内的锁文件，不要用不同 Bun 版本重新生成；
- 仓库与离线发布契约检查需要 Git、Python 3.9+ 和 ripgrep（`rg`）；额外发布工具见 `docs/RELEASING.md`；
- 默认测试采用确定性 fixture，无需真实 Provider 凭据；首次解析依赖需要网络或预置缓存。

迭代时使用最小相关门禁，创建 pull request 前运行默认验证：

| 变更范围 | 命令 |
|---|---|
| 默认 Java reactor | `./mvnw -B -ntp verify` |
| 单模块及其依赖 | `./mvnw -B -ntp -pl :artifact-id -am test` |
| 格式检查 | `./mvnw -B -ntp spotless:check` |
| Java 格式化语义 | `python3 scripts/verify-java-formatting.py` |
| 文档 | `python3 scripts/verify-documentation.py` |
| 仓库边界 | `sh scripts/verify-repository-boundaries.sh` |
| 覆盖率 | `./mvnw -B -ntp -Pcoverage verify` then `sh scripts/check-kernel-coverage.sh` |
| 共享 Web renderer | `cd product/clients/web && bun install --frozen-lockfile --ignore-scripts && bun run verify` |
| Electron Desktop 外壳 | `cd product/clients/desktop && bun install --frozen-lockfile --ignore-scripts && bun run verify` |

Java 格式检查目前只检查行尾空白和文件末尾换行。编辑源码时保留既有缩进和折行。由于 PrinceOfSpace 2.2.0 会改变转义 Java 字符串字面量的实际执行值，结构化格式化已关闭。格式化回归测试将根 POM 的精确配置应用于临时 Java fixture，在格式化前后编译和执行，对比转义 JSON、反斜杠、Unicode、文本块和字符字面量的 UTF-16 值。CI 在每个支持的 JDK 上运行此回归；未来任何结构化格式化工具启用前必须通过。格式设置不改变 Java 编译或测试行为。

提交审查前运行 CI 使用的覆盖率和文档门禁：

```bash
./mvnw -B -ntp -Pcoverage verify
sh scripts/check-kernel-coverage.sh
python3 scripts/verify-documentation.py
```

通过 Testkit 生成的内核聚合覆盖率门禁要求至少 80% 行覆盖率及 70% 分支覆盖率。普通 `./mvnw -B -ntp verify` 仅作为快速内循环。

公共 API、依赖或打包变更还必须构建并验证与 CI 一致的发布证据：

```bash
./mvnw -B -ntp -Prelease-artifacts package -DskipTests
sh scripts/verify-release-candidate.sh
```

未经审查的迁移决定不得新增兼容性排除项。完整发布流程见 `docs/RELEASING.md`。

可选 CompileFlow bridge 还需要本地安装 `com.alibaba.compileflow:compileflow-api:2.0.0-SNAPSHOT`，然后执行：

```bash
./mvnw -B -ntp -Pcompileflow-integration verify
```

## 设计要求

1. 保持唯一由 Longo 掌握的 model → tool → model 控制路径。Provider adapter 提供模型调用，不执行工具或隐藏另一个循环。
2. 在边界上将模型输出、远端上下文和工具结果视为不可信。无效 schema 必须在派发前失败；无效值必须在业务 handler 执行或提交前失败。
3. 不要将派发后超时或取消转换成虚假的未执行证明。保留 `MODEL_OUTCOME_UNKNOWN` / `TOOL_OUTCOME_UNKNOWN`。
4. 保持 `longo-api` 仅依赖 JDK 且与协议无关。Spring、MCP、A2A、OpenTelemetry、存储和 CompileFlow 位于适配器。
5. 每个新状态转换、失败分类或公共契约都应有聚焦的一致性测试。避免绕过真实运行时路径的大量 mock 测试。
6. 不要加入推测性的 Manager/Factory/Provider 层。新增抽象至少需要两个实际调用者，或存在无法局部表达的正确性边界。

公共 API 变更必须说明迁移影响、序列化和事件 schema 影响，以及为什么不能保持 package-private。每个包应命名其语义所有者，禁止泛化的可见性导向命名空间。仅供第一方跨制品协作所需的 public 字节码必须使用语义包，并记录在 `scripts/unsupported-public-api-prefixes.txt`。

文档必须与当前实现一致。使用相对链接，说明前置条件及限制，并将示例链接到可运行代码。新增、移动或删除文档后执行 `python3 scripts/verify-documentation.py`。

英文与简体中文文档的工作流程、术语及审查检查见 [文档与双语维护](docs/LOCALIZATION.zh.md)。

## Pull request

保持变更聚焦并解释：

- 修复的失败模式或用户使用障碍；
- 考虑的备选方案；
- 新增测试；
- 兼容性和依赖体积影响；
- 文档不应继续作出的声明。

申请审查前确认：

- PR 包含一个逻辑变更并指出相关 issue；
- 行为变更有聚焦测试，用户可见变更更新 changelog 或解释无需更新的原因；
- 公共 API 变更描述迁移、兼容性、序列化和事件影响；
- PR 记录相关本地命令及其结果；
- 文档与示例匹配最终实现；
- 不包含生成输出、凭据或敏感 Provider/Session 数据。

不要提交生成的 `target/`、IDE 状态、凭据、Provider response 或 Session 数据。
