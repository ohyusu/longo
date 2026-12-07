# 发布 Longo

[English](RELEASING.md) | 简体中文

根 POM 定义候选版本。已经发布的 Maven coordinates 不可变。上传前运行候选版本 workflow。

## 前置条件

- 发布 commit 已审查，工作树干净。
- `JAVA_HOME` 和 `PATH` 为 Maven、`javap` 及发布验证器选择同一 JDK 17 工具链。官方 workflow 固定 Temurin `17.0.20+8`。
- 提供 Git、Python 3.9+、ripgrep（`rg`）、`jq` 和已安装 Maven 可执行文件（`mvn`），用于源码、制品及隔离消费者检查。消费者必须能从 Maven Central 解析第三方依赖。
- 根 POM 版本为非 SNAPSHOT，且与预期 `v...` tag 相符。
- `product/clients/desktop/package.json` 与根 POM 具有相同发布版本；Desktop workflow 在打包前拒绝不匹配 tag。
- `CHANGELOG.md` 及声明的 API 合同完整。

按发布源码中记录的[配对版本](../integrations/compileflow/README.zh.md)构建可选的 CompileFlow 集成。

## 审查发布历史

审查拟发布的源码树、可达 commit 和 ref。不得发布私有文件、凭据或无关本地 ref。

在完整 checkout 中，发布前执行限定范围的历史门禁：

```bash
python3 scripts/release_source_policy.py --root . --history "$(git rev-parse HEAD)"
```

门禁检查精确 commit 可达的每个不同 tree，检测禁止的源码路径、公开文档中的本地 checkout 路径和文本源码中高置信度凭据形态。它拒绝浅历史，不扫描无关本地 backup ref。真实 release-tag 源码检查自动运行该门禁。这是限定范围的源码策略检查，不替代秘密扫描或对 commit message、贡献者信息及所有预期公开 ref 的审查。

仅发布明确审查过的 branch 和 release tag。永不从工作仓库 mirror push 或 push all refs：本地工具 snapshot、backup ref 和私有审查历史不属于公开项目。源码归档与发布证据必须标识最终审查的公开 commit 和 tree。

## 持续验证

托管工作流仅在公开仓库使用标准 GitHub 托管运行器。私有仓库使用本地命令；被跳过的任务不能计为检查通过。不要启用付费运行器、私有仓库的付费安全功能或自动在线模型请求。普通诊断报告短期保留，发布证据单独保存。

普通推送和拉取请求运行 JDK 17 SDK、客户端及源码契约检查。手动触发 [CI 工作流](../.github/workflows/ci.yml) 并设置 `full_validation=true`，可执行额外的 JDK 21/25、PostgreSQL、离线评测及浏览器端到端检查。发布证据流程在构建和验证候选版本前执行完整验证。原生 Desktop、物理数据库恢复、Collector、审计和长时间稳定性检查按实际能力验收需要手动触发。

在线模型兼容性测试为可选项，须明确触发并确认使用已有免费调用额度，不是离线 SDK 构建的前置条件。签名桌面安装包独立于源码与 SDK 发布，并需要已有签名凭据。

## 构建候选版本

```bash
sh scripts/check-release-source.sh "v$(./mvnw -q -DforceStdout help:evaluate \
  -Dexpression=project.version)"
sh scripts/verify-workflow-action-pins.sh
./mvnw -B -ntp -Prelease-artifacts clean verify
sh scripts/verify-release-reproducibility.sh --compare-tested-candidate
sh scripts/package-source-release.sh \
  "/absolute/new/longo-$(./mvnw -q -DforceStdout \
    help:evaluate -Dexpression=project.version)-source.tar.gz" \
  "v$(./mvnw -q -DforceStdout help:evaluate -Dexpression=project.version)"
```

当前发布范围包含十九个 Java artifact，由 `scripts/release-modules.txt` 与 `scripts/release-artifact-variants.json` 定义，包括同版本第一方 Protocol 和 Session codec artifact、嵌入式 HTTP preview 适配器、远端 Session client 和本地 diagnostics。[兼容性政策](COMPATIBILITY_POLICY.zh.md)定义公开合同。

成功的当前候选运行产生 `target/release-staging/`，包含选定发布 binary、source 和 Javadoc JAR 集合、POM、法律文件、聚合 CycloneDX 1.6 SBOM 及 `SHA256SUMS`。验证器还检查稳定 automatic module name、嵌入 LICENSE/NOTICE 文件、API 仅 JDK 依赖的接口面、kernel footprint 预算（API、Core 和 Protocol JAR 大小，加上经审查的五 JAR、4 MiB Core runtime allowlist），以及真实发布不存在 SNAPSHOT 依赖。staging 前，JDK 17 还重新生成所有选定 JAR 的有效公开 classfile 接口面，与已审查 `docs/reference/PUBLIC_API_BASELINE.txt` 比较受支持公开类型、其泛型签名、擦除后 descriptor 及常量；任何增加、移除或变更均失败。

`scripts/release-modules.txt` 记录 Java module 身份；`scripts/release-artifact-variants.json` 还固定精确 variants、parent/BOM POM、唯一 Harness `tests` 测试 classpath attachment 与已有 parent `cyclonedx` JSON metadata attachment。发布范围门禁证明默认 reactor 恰好为这些选定 Java artifact、BOM 及显式非发布的 Product/example 和孵化制品；Central Profile 排除非发布制品，同时保留对 `VALIDATED` deployment 的人工审查。之后，下游 smoke consumer 从 staged Parent/JAR/POM 字节重建 Maven repository，将所有选定坐标解析到新的 local repository，比较解析字节，并在 Java 17 module path 编译有代表性的受支持公开入口。内部 Protocol/codec 发布不使其协作类型成为受支持公开 API。

随后构建第二个独立消费者，它只直接依赖 API 和 Core；Core 传递引入 Protocol。该消费者从实际解析出的制品运行模型 → 工具 → 模型循环。外部消费者使用私有 repository、显式最小 user/global settings 与受控 Maven/JVM 启动环境；这个消费者边界不认证 upstream build 环境。独立 File-only plain/BOM lane 保留固定业务 fixture 并比较实际解析图；仅 BOM 管理的 coordinates 不增加运行时依赖。Protocol 和 HTTP 各有独立 staged consumer：每个导入候选 BOM，仅声明自己的 artifact，不指定显式依赖版本。发布消费者门禁分别在新的私有 Maven repository 中解析，检查精确第一方依赖闭包及 staged JAR/POM 字节，并在 classpath 和 module path 上运行严格 reader 或经认证的 loopback HTTP fixture。它们是有界 smoke test，不是通用 Protocol API 稳定性或远端部署资格。File 或 all-modules fixture 都不替代这些 lane。

已发布 JAR 当前暴露稳定 automatic module name，因此 runtime smoke 使用 `ALL-MODULE-PATH` 解析完整 Maven 派生路径，不假设部分显式 JPMS 图可以承载 automatic-module 传递依赖。

根据这两个机器可读 manifest 派生预期 Maven 载荷与 staged 文件身份。Java variants、parent/BOM POM、Harness tests attachment、发布 metadata 和 distribution 法律文件各有不同角色。parent CycloneDX attachment 使用同一 staged 聚合 SBOM 字节，采用其 Maven 文件名；不要在 flat staging 重复。精确身份集合与哈希管控接纳。应从实际 plugin 输出记录签名后的 Central bundle inventory，不从历史 staging 计数推断。

源码检查要求工作树干净且发布标签指向 `HEAD`。发布证据与 Central 验证工作流固定 Temurin `17.0.20+8`。两者先保存通过测试的构建产物清单，再在隔离目录中对同一 Git 可见源码执行两次干净构建。三个构建的 `SHA256SUMS` 必须完全一致。即使使用 `--release 17`，不同编译器或 Javadoc 版本仍可能生成不同字节。全部外部 GitHub Actions 独立检查完整 40 字符 commit revision，涵盖 `.yml` 及 `.yaml` workflow；版本注释仅辅助审查，永不作为可执行信任锚。

源码打包器只接受干净 Git `HEAD`（真实 release 还要求 tag 指向该精确 commit），使用 `git archive` 加无时间戳 gzip，要求完整、checksum 固定的 Maven Wrapper，解包并重新验证单一归档根目录，拒绝 AppleDouble、`.DS_Store`、构建输出、`node_modules`、VCS 状态及常见本地凭据文件。其 checksum 日志还报告精确 commit 与 tree 身份，使 CI 证据能够绑定源码归档、测试、SBOM 及发布制品到同一 revision。

源码接纳还将每个归档条目与已审查 Git tree 对比，包括每个文件的字节和 mode。预期的全部源码、测试、resource、构建输入及公开文档均必须位于该 commit；部分验证 snapshot 不是源码 release。发布前从公开 tree 移除私有研究、本地审查报告、生成的证据、日志及凭据。不要用 `export-ignore` 隐藏跟踪内容或削弱完整 tree 检查。

源码策略检查公开文档中的绝对本地 checkout 路径，以及 Git index 文本源码中高置信度凭据形态。使用仓库相对路径、环境变量和合成占位符。诊断标识文件和规则，而非匹配的凭据。二进制载荷和其他秘密格式需要独立审查。`python3 scripts/release_source_policy.py --root . --working-tree` 预览拟提交 tree，包括未忽略的新文件，但不授予 index 资格。这个限定范围内容检查补充而非替代秘密扫描与预期公开历史的人工审查。

产品源码门禁在创建或接纳源码归档前，也验证完整、固定的 Bun 许可 inventory。每份声明材料必须为非空 regular file 且 SHA-256 与记录一致；native component inventory 与保留的 Bun 源码目录必须一致。它验证保留材料，不证明每种可能的第三方义务都针对每个分发目标二进制得到满足。

原始执行证据有单独的保留/checksum 边界：本地 `target/` 及 `*.log` 被忽略，源码发布禁止跟踪的 `target` 路径。不要为满足证据 manifest 强制跟踪构建输出，也不要假设普通 `git add` 包含每个原始执行文件。

source 和 Javadoc attachment 有意限定在 `release-artifacts` Profile。普通 `./mvnw verify` 是 JDK 17/21/25 runtime 兼容路径，不依赖特定版本的 Javadoc 行为；固定 JDK 17 发布路径仍是完整 DocLint 及发布到 Central 的字节的唯一 authority。

仅针对当前开发 snapshot 的本地 dry run：

```bash
ALLOW_SNAPSHOT_RELEASE=1 sh scripts/verify-release-reproducibility.sh
sh scripts/verify-non-snapshot-release.sh
```

合成非 SNAPSHOT 门禁打印其私有临时证据目录。它在 checkout 外保留捕获的源码归档摘要、合成版本、实际退出状态、staging checksums、artifact inventory 和有界 consumer 回执。成功导出移除大型临时构建树；失败导出保留现场用于诊断。这些本地回执不授予 Git commit 资格，不替代带 tag 的发布证据。不要提交 Git。

第一条命令检查当前开发 snapshot 的可重现性。第二条仅在隔离临时 copy 中创建 `0.0.0-release-smoke` 并更新全部 reactor POM。版本转换使用 `-DupdateBuildOutputTimestampPolicy=never` 保留受源码控制的 `project.build.outputTimestamp`，因此重复转换不向 parent POM 或 JAR 条目引入墙钟时间戳。门禁执行真实非 SNAPSHOT 验证器，拒绝任何 staged SNAPSHOT 引用或非发布模块，并编译隔离下游 Maven 消费者。两条命令均不改变工作树。

snapshot 例外不削弱真实 tag workflow；release tag 仍拒绝 SNAPSHOT 版本。

## 公开 Java API

使用 JDK 17 将候选 JAR 与已审查的公开 API inventory 对照验证：

```bash
JAVA_HOME=/path/to/jdk17 sh scripts/verify-public-api.sh
```

如有意变更 API，重建候选 JAR，使用同一命令加 `--update` 运行，审查 inventory diff。

## Tag 与来源证明

发布标签必须为 `v${project.version}`。`Release evidence` 工作流执行完整 CI，在 JDK 17 重建候选版本、验证可重现性、上传证据并扫描实际解析的依赖清单。标签运行还打包经过审查的 Git 源码，并使用 GitHub OIDC/Sigstore 为 Maven 暂存制品、源码归档和校验和生成来源证明。工作流通过后，下载其 `longo-source-<run-id>` 制品，将其中的 `longo-<version>-source.tar.gz` 及对应 `.sha256` 文件原样附加至 GitHub Release。不要重新生成这些文件，也不要移动或复用发布标签。

## Longo Code Terminal

Terminal 归档必须包含经验证的 `node-licenses/` notices、inventory 和许可证文本，以及带固定 runtime 源码引用和 upstream notices 的 `bun-runtime-licenses/`。distribution verifier 与 release packager 检查 inventory 及实际文件字节；法律输入缺失使构建失败。发布独立二进制前，审查其中 bundled runtime 针对该二进制的适用源码和重链接义务。仅携带 notices 不证明所有再分发要求已经满足。

## Longo Code Desktop

按需手动触发 Desktop 平台验证，在三个原生运行器上构建未打包应用。普通变更验证共享界面和 Desktop 外壳，无需为所有平台打包。将签名安装包附加到 GitHub Release 时，先创建带标签的 release，再触发 [Desktop workflow](../.github/workflows/desktop-platform.yml)，指定其 tag 和 `publish_installers=true`。[Desktop 发布指南](../product/clients/desktop/README.zh.md#发布边界)给出命令及签名要求。

| 平台 | 公开制品 | 受保护发布输入 |
|---|---|---|
| macOS | 已签名/notarized DMG、ZIP、`latest-mac.yml` | `MACOS_CSC_LINK`、`MACOS_CSC_KEY_PASSWORD`、`APPLE_API_KEY`、`APPLE_API_KEY_ID`、`APPLE_API_ISSUER` |
| Windows | 已签名 NSIS EXE、blockmap、`latest.yml` | `WINDOWS_CSC_LINK`、`WINDOWS_CSC_KEY_PASSWORD` |
| Linux | AppImage、DEB、`latest-linux.yml` | 无 |

源码发布和本地未签名安装包不需要付费签名服务。没有现成签名凭据时不要请求签名安装包；本地未签名包不是已签名或公证的正式安装包。

macOS 和 Windows 签名凭据留在各自原生构建任务中。各平台验证打包布局并运行生命周期 smoke test。upload job 检查全部三个 updater manifest，写入 `SHA256SUMS`，通过 GitHub OIDC attestation assets 和 checksum 文件。在将 assets 附加至已有 release 前再次验证选定 tag。已有 assets 保留其原字节。

预发行应用版本接纳预发行更新；稳定版本不接纳。降级、后台下载和退出时安装保持禁用。因此 GitHub Release 提供薄 Electron Host 已消费的 metadata，不在共享 Renderer 或 Java Agent Runtime 中创建更新状态。

当前矩阵发布各托管 runner 选择的原生架构。在其原生 packaged smoke 通过、同平台 updater manifests 合并为唯一规范 manifest 前，不声称支持额外架构。

## Maven Central

- 配置真实 GitHub repository 与受保护 release environment，且 Central Portal 显示发布者的 `io.github.ohyusu` namespace 为 **Verified**。仅 GitHub handle 或 POM groupId 匹配不授予发布 authority。
- 签名 key 仅供受保护的 preparation job 使用。Central Portal 凭据仅注入显式 upload 步骤。

为不可变 release tag 运行 `Maven Central validation`。其无凭据 job 验证精确源码 commit、完整候选版本和可重现性，再导出 commit/version 及 SHA256SUMS 摘要。受保护 job checkout 该精确 commit，证明 tag 仍标识它。配置 environment reviewers，并以 `MAVEN_GPG_PRIMARY_FINGERPRINT` 配置授权主 GPG fingerprint。签名 subkey 必须绑定该 primary key。

固定 Central plugin 0.12.0 始终设置 `skipUpload=true` 和 `ignorePublishedComponents=false`。因此 `-Dcentral.publish=true clean deploy` 仅准备本地已签名 bundle，不产生远端 VALIDATED 回执。准备完成后 workflow 重建 staging，将未签名 manifest digest 与第一 job 比较，并验证实际 ZIP 载荷集合、字节、四种 checksum 及每个 detached signature。签名只用本地 key。正式 bundle/upload 接纳必须有源码 commit/tree/tag/version；null 源码身份仍是本地准备。验证完成后禁止用 Maven deploy 重新生成上传字节。

`upload_for_validation` 默认为 false。显式启用且受保护 environment 批准成功后，只有 upload 步骤收到 Central 凭据。它通过 Portal API 将已验证 ZIP 作为 USER_MANAGED 上传，使用字节已重新哈希的私有 open file descriptor。它在轮询 VALIDATED 前记录 deploymentId。超时或未知 upload response 不授予重试权：保留证据，检查原 deployment，使用其 ID 继续。不执行自动 publish/drop。最终公开发布仍是单独授权的 Portal 动作。手动上传同一已验证 ZIP 是调查 API 失败后的回退，而非无记录的第二次尝试。

Harness tests attachment 属于同版本内部 test-classpath 协作，并非稳定 SDK API 或新 module。它包含实际测试 Java 源码与 LICENSE/NOTICE。来源证明门禁将冻结源码及编译器 input/output 列表绑定到每个实际 class 和 JAR 字节，不证明编译器语义。独立 tests consumer 显式提供 JUnit/AssertJ，编译继承的 corpus seam 并加载实际 tests/main JAR；不执行 conformance 行为，也不将两个相同 module name 的 JAR 放到 module-path。`target/release-evidence/` 分开保留这些检查，不混入可重现 staged payload。未知 classifier/metadata 会拒绝，而不是静默发布。

采用此路径前，运行离线 helper 反例和真实 bundle-only 合成非 SNAPSHOT 准备，使用一次性签名 key 且无 Central 凭据。这不授予真实 release signer、完整当前发布或外部上传资格。实际受保护的正式运行提供这些独立资格，配置本身不提供。

## 失败与回滚

- Central publish 前：丢弃 deployment，修复源码并创建新候选版本。
- Central publish 后：永不覆盖、删除或移动 tag。发布带显式迁移说明的纠正 patch/pre-release 版本。
- GitHub attestation 证明来源，不证明正确性；消费者与 release job 仍须验证测试、兼容性、SBOM 及哈希。
