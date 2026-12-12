# 发布 Longo

[English](RELEASING.md) | 简体中文

根 POM 定义发布版本。只发布经过审查和验证的制品；已发布的 Maven 坐标及发布标签不可修改。源码归档、Java SDK 和签名桌面安装包是不同的交付物，不要求同时发布。

## 前置条件

- 审查发布提交及历史，确保工作区干净。
- JAVA_HOME 和 PATH 为 Maven、javap 及发布脚本选择同一个 JDK 17。官方发布工作流固定 Temurin `17.0.20+8`。
- 安装 Git、Python 3.9+、ripgrep、jq 和 Maven。独立消费者需要能解析第三方 Maven 依赖。
- 根 POM 使用非 SNAPSHOT 版本，与预期 `v<version>` 标签一致。Desktop 包版本也要匹配根 POM。
- 更新两种语言的变更日志及相关 API 契约，审查双语文档后再更新其摘要。

需要验证可选 CompileFlow 集成时，构建[配套上游版本](../integrations/compileflow/README.zh.md)。Managed 执行有独立的 JDK 21+ 要求，Java SDK 以 17 为编译目标并不会改变该要求。

## 审查发布历史

审查拟公开的源码、可达提交及 ref。在完整源码目录执行：

```bash
python3 scripts/release_source_policy.py --root . --history "$(git rev-parse HEAD)"
```

检查覆盖原提交可达的每个不同文件树，识别禁止发布的路径、公开文档中的本地源码目录及文本中高置信度凭据。浅历史会被拒绝。带标签的源码发布也执行同一检查。提交说明、作者信息、二进制输入及其他秘密格式仍需单独审查。

只推送拟公开的分支和标签，不 mirror push 或推送全部本地 ref。从公开文件树移除私有研究、评审结果、生成日志及凭据，不用 export-ignore 隐藏已跟踪内容。

## 持续验证

公开仓库使用标准 GitHub 托管运行器；私有开发可在本地验证，跳过的任务不计为通过。本发布流程不要求付费运行器或私有安全附加服务。

普通推送和 PR 执行 JDK 17 SDK、客户端及源码检查。需要 JDK 21/25、PostgreSQL、离线评测和浏览器端到端验证时，触发 [CI 工作流](../.github/workflows/ci.yml)，设置 `full_validation=true`。发布证据流程会调用完整 CI。需要发布对应能力时，另行执行 Desktop、物理恢复、Collector、审计和长时间运行验证。

在线模型兼容性验证是可选项，只在明确授权且有可用额度时请求。源码及 SDK 发布不要求付费模型调用或桌面签名凭据。短期诊断资料与需要保留的发布证据分开保存。

### 复用验证证据

固定候选提交进行验收，不要为每次中间改动启动完整平台矩阵。手动触发工作流前，先核查同一提交及所需配置的已有运行，例如：

```bash
gh run list --workflow desktop-platform.yml --commit "$(git rev-parse HEAD)" \
  --limit 20 --json databaseId,displayTitle,status,conclusion,url
```

Desktop 运行标题区分未签名验证与正式发布，并记录选定的 macOS 运行器。复用配置一致的在途运行或已成功完成的运行；证据缺失、过期或配置不同均不算通过。每个候选版本由一位维护者协调验收，不要为查询进度而重复触发完整工作流。运行器分配失败时，待资源可用后仅重跑同一提交的受影响任务；代码或配置失败时，修复根因并验证修正后的提交。Maven Central 返回 HTTP 429 时，不要反复重试，应遵守限流并复用依赖缓存。不得将跳过、取消或证据不完整的检查视为通过。

## 构建候选版本

审查后，确认预期的本地发布标签已经存在，并指向候选 HEAD。以下命令检查该标签，构建 SDK 并生成新源码归档，不上传 Maven 包或发布 GitHub Release：

```bash
sh scripts/check-release-source.sh "v$(./mvnw -q -DforceStdout org.apache.maven.plugins:maven-help-plugin:evaluate \
  -Dexpression=project.version)"
sh scripts/verify-workflow-action-pins.sh
./mvnw -B -ntp -Prelease-artifacts clean verify
sh scripts/verify-release-reproducibility.sh --compare-tested-candidate
sh scripts/package-source-release.sh \
  "/absolute/new/longo-$(./mvnw -q -DforceStdout \
    org.apache.maven.plugins:maven-help-plugin:evaluate -Dexpression=project.version)-source.tar.gz" \
  "v$(./mvnw -q -DforceStdout org.apache.maven.plugins:maven-help-plugin:evaluate -Dexpression=project.version)"
```

Java 发布包含 `scripts/release-modules.txt` 中的十九个制品。`scripts/release-artifact-variants.json` 固定二进制、源码、Javadoc、POM、Parent/BOM、Harness tests 附件及 Parent CycloneDX 元数据附件；Product、示例及其他不发布模块不进入 Central。[兼容性政策](COMPATIBILITY_POLICY.zh.md)规定受支持 API，发布 Protocol 或编解码器不代表其中所有类型都是稳定接口。

候选构建成功后，`target/release-staging/` 包含所选制品、法律文件、CycloneDX 1.6 SBOM 和 SHA256SUMS。检查自动模块名称、JAR 内 LICENSE/NOTICE、API 仅依赖 JDK、API/Core/Protocol JAR 体积预算，以及经审查的五个 JAR、4 MiB Core 运行依赖上限。真实发布不允许 SNAPSHOT 依赖。Parent CycloneDX 附件复用聚合 SBOM 的原字节，不额外复制到平铺目录。以清单确定预期发布文件，不依赖历史文件数量。

暂存前，JDK 17 从实际 classfile 生成公共 API 清单，与 `docs/reference/PUBLIC_API_BASELINE.txt` 比较。受支持类型、泛型签名、擦除后描述符或常量的增加、删除及变化，都需要先审查并更新基线。

独立 Maven 消费者在新的私有仓库内，以明确的最小 Maven 设置和受控启动环境解析实际暂存制品，验证：

- 选定制品及代表性公共 API 在 Java 17 模块路径上可用。
- 仅直接依赖 API 和 Core 的应用可以运行模型 → 工具 → 模型循环，Protocol 通过传递依赖解析。
- File 模块分别通过显式版本和 BOM 接入。
- Protocol-only 和 HTTP-only 消费者导入 BOM 后，解析确切的项目内依赖集合，并分别在 classpath 和 module path 运行严格读取器或经认证的本地 HTTP 测试。

发布 JAR 使用自动模块名称，所以模块路径验证采用 ALL-MODULE-PATH。这些验证针对所选制品依赖图，不证明任意上游构建环境或混合版本兼容。源码和 Javadoc 附件由 release-artifacts profile 生成；普通 verify 验证运行兼容性，不依赖发布专用 DocLint。

发布及 Central 工作流使用固定 JDK，保存已测试的暂存清单，再在隔离目录中对同一 Git 源码进行两次干净构建。三个 SHA256SUMS 必须一致。即使采用 --release 17，编译器和 Javadoc 版本仍会影响制品字节。全部外部 Action 在两种 YAML 后缀中均需固定为完整 40 字符提交。

源码打包检查干净 HEAD、指定标签的身份、源码策略、当前协议、Maven Wrapper 校验和、产品及许可证材料、文档链接及完整双语覆盖。使用 git archive 和不带时间戳的 gzip，逐项核对归档路径、字节及文件模式与 Git 文件树一致，解包到单个根目录后再次检查产品与文档。拒绝 node_modules、构建输出、本地凭据和版本控制状态等内容。输出文件及校验和路径必须是新的。如果第二个文件发布失败，第一个可能已保留；脚本报告失败，不删除其他方占用的路径。

使用 `python3 scripts/release_source_policy.py --root . --working-tree` 预览拟提交源码，其中包括未忽略的新文件，但不代表 index 已通过检查。公开文档使用相对路径和合成占位符。构建报告和日志保留在公开文件树之外。Bun 许可清单检查已保留的材料及摘要；实际二进制再分发义务另行审查。

仅检查当前开发快照时，可以运行：

```bash
ALLOW_SNAPSHOT_RELEASE=1 sh scripts/verify-release-reproducibility.sh
sh scripts/verify-non-snapshot-release.sh
```

第一条检查快照可重现性。第二条在隔离副本中创建 `0.0.0-release-smoke`，以 updateBuildOutputTimestampPolicy=never 转换全部模块 POM，执行真实非 SNAPSHOT 验证及独立消费者检查。两者都不修改工作区。合成检查打印私有证据目录，保存源码归档摘要、版本、退出状态、暂存校验和、文件清单和消费者回执；成功后清理大型临时构建目录，失败时保留诊断。不要提交这些文件。开发验证不能代替正式标签验收，也不允许正式发布 SNAPSHOT。

## 公开 Java API

使用 JDK 17 对照候选制品与已审查的 API 清单：

```bash
JAVA_HOME=/path/to/jdk17 sh scripts/verify-public-api.sh
```

有意修改 API 时，重建候选 JAR，以相同命令加 `--update` 重新生成清单，并在提交前审查差异。

## Tag 与来源证明

标签必须为 `v${project.version}`，指向经过审查的候选提交。Release evidence 工作流执行完整 CI、重建及可重现检查，上传证据并扫描实际依赖。标签运行通过 GitHub OIDC/Sigstore 为 Maven 暂存制品、源码归档及校验和生成来源证明。下载工作流的 `longo-source-<run-id>` 制品，将其中 `longo-<version>-source.tar.gz` 及对应 .sha256 原样附加到 GitHub Release。不要重新生成、移动或复用标签。

## Longo Code Terminal

Terminal 归档包含已验证的 node-licenses 清单及许可证文本，另有 bun-runtime-licenses 中的固定源码引用和上游声明。缺失或修改法律文件将导致打包失败。分发独立二进制前，审查内置运行时适用的源码和重链接义务；仅附带声明不代表满足全部再分发要求。

## Longo Code Desktop

按需在三个原生运行器执行 Desktop 平台验证。普通改动只需验证共享界面及外壳，不必每次为所有平台生成安装包。需要签名安装包时，先创建带标签的 release，再针对该 tag 触发 [Desktop 工作流](../.github/workflows/desktop-platform.yml)，设置 `publish_installers=true`。见 [Desktop 发布指南](../product/clients/desktop/README.zh.md#发布边界)。

通过验证的解包应用会保留 30 天，文件名为 `longo-code-<OS>-<ARCH>.tar.gz`。用 `tar -xzpf` 解压可以保留可执行权限和符号链接。

| 平台 | 公开制品 | 受保护输入 |
|---|---|---|
| macOS | 已签名并公证的 DMG、ZIP、latest-mac.yml | MACOS_CSC_LINK、MACOS_CSC_KEY_PASSWORD、APPLE_API_KEY、APPLE_API_KEY_ID、APPLE_API_ISSUER |
| Windows | 已签名 NSIS EXE、blockmap、latest.yml | WINDOWS_CSC_LINK、WINDOWS_CSC_KEY_PASSWORD |
| Linux | AppImage、DEB、latest-linux.yml | 无 |

源码发布及本地未签名包无需付费签名服务。没有现成凭据时不请求签名安装包；本地未签名包不等于已签名或公证的安装包。

macOS、Windows 签名凭据留在各自原生任务。各平台检查打包布局及生命周期，上传任务检查三个更新清单、生成 SHA256SUMS、为制品和校验和生成来源证明，并重新检查标签后附加到已有 release。保留原有附件字节。

预发行版本可接收预发行更新，稳定版本不接收。禁止降级、后台下载及退出时安装。发布矩阵只覆盖实际运行器的架构；新增架构需通过原生安装包冒烟测试，并为同一平台合并唯一规范更新清单。

## Maven Central

先确认 Central Portal 已授予 `io.github.ohyusu` 命名空间的发布权限，GitHub 用户名或 groupId 匹配不等于授权。保护发布环境、签名密钥及 Central 凭据。

针对不可变标签运行 Maven Central validation。无凭据任务检查源码、候选版本及可重现性，导出提交、版本和 SHA256SUMS 摘要。受保护任务检出同一提交并重新检查标签。配置环境审批人和 MAVEN_GPG_PRIMARY_FINGERPRINT，签名子密钥必须属于指定主密钥。

Central 插件 0.12.0 使用 skipUpload=true 和 ignorePublishedComponents=false。因此 `-Dcentral.publish=true clean deploy` 只准备本地签名包，不产生远端 VALIDATED 部署。工作流重新构建暂存目录、比较第一任务的未签名清单，并检查实际 ZIP 文件集合、字节、四种校验和及每个独立签名。正式签名包和上传需要 commit/tree/tag/version 身份；缺少源码身份的包只属于本地准备。不得在验证后再次 deploy 生成上传字节。

`upload_for_validation` 默认 false。只有明确开启且通过受保护环境审批后，上传步骤才取得 Central 凭据。通过 Portal API 将已验证的 ZIP 以 USER_MANAGED 方式上传，使用私有文件描述符中已重新校验的原字节。轮询 VALIDATED 前保存 deploymentId。上传超时或结果未知时，先核查原部署并沿用原 ID，不因响应丢失而另发上传。流程不自动发布或丢弃部署；公开发布需要另行授权的 Portal 操作。手动上传相同 ZIP 只能在核清原尝试后作为回退方式。

恢复查询时下载原始签名包归档。沿用原命令的 ZIP、包回执、预期摘要、输出路径及同目录的 `upload-receipt.ack.json`，将 `--upload-user-managed` 替换为 `--resume-only`。脚本核对源码和包后只查询原部署。只有意图记录而无确认回执时，须先在 Portal 核清结果。工作流阻止原作业重跑上传，也会拒绝同标签仍有上传意图归档时的新提交。归档有保留期，旧部署需另行核验后再授权新尝试。

Harness tests 附件包含真实测试源码及 LICENSE/NOTICE，只用于同版本内部测试协作，不是稳定 SDK API。来源检查将固定源码、编译器输入/输出列表与实际 class 和 JAR 绑定。独立测试消费者显式提供 JUnit/AssertJ，编译继承的测试接口，不执行一致性测试，也不把两个同模块名 JAR 放到 module path。证据保存在 target/release-evidence，不混入可重现发布文件。拒绝未知 classifier 和元数据。记录实际签名包清单，不从历史暂存数量推算。

使用 Central 前，执行离线反例检查及合成非 SNAPSHOT 签名包准备，使用一次性签名密钥且不提供 Portal 凭据。这不授予真实签名者、发布或上传资格。

## 失败与回滚

- 发布前，核查原部署，需要时明确丢弃，修复源码后创建新候选。
- 发布后，不覆盖制品或移动标签，发布带迁移说明的修正版或预发行版本。
- 来源证明不代表正确性，仍需分别验证测试、兼容性、SBOM 及哈希。
